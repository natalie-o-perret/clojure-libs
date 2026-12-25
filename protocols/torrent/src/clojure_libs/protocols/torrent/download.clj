(ns clojure-libs.protocols.torrent.download
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.bitfield :as bitfield]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.peer :as peer]
            [clojure-libs.protocols.torrent.piece :as piece]
            [clojure-libs.protocols.torrent.tracker :as tracker]
            [clojure.string :as str])
  (:import [java.net InetSocketAddress Socket]
           [java.security SecureRandom]
           [java.util Arrays]))

(defn new-peer-id ^bytes []
  (let [id (byte-array 20)]
    (.nextBytes (SecureRandom.) id)
    (System/arraycopy (b/bytes "-CL0001-") 0 id 0 8)
    id))

(defn- check-cancel! [options]
  (when (or (.isInterrupted (Thread/currentThread))
            (and (:cancelled? options) ((:cancelled? options))))
    (throw (ex-info "Torrent download cancelled" {:type ::cancelled}))))

(defn- receive-piece! [session index hash length options]
  (let [{:keys [socket state]} session
        timeout-ms (:timeout-ms options)
        assembly (piece/create index hash length)
        progress (volatile! (+ (System/nanoTime) (* timeout-ms 1000000)))
        send! #(peer/write-message (.getOutputStream ^Socket socket) %)]
    (loop [pending {}]
      (check-cancel! options)
      (cond
        (piece/complete? assembly) (piece/verified-data assembly)
        (and (:known? @state) (not (bitfield/has? (:bits @state) index)) (empty? pending)) nil
        :else
        (let [pending (loop [pending pending]
                        (if (or (:choked? @state) (>= (count pending) 5))
                          pending
                          (if-let [{:keys [begin length]} (piece/next-request! assembly)]
                            (do (send! {:id :request :payload (peer/format-request index begin length)})
                                (recur (assoc pending begin length)))
                            pending)))
              message (peer/read-message (peer/deadline-input socket @progress #(check-cancel! options)))]
          (if (nil? message)
            (recur pending)
            (let [{:keys [id payload]} message
                  first? (:first? @state)]
              (swap! state assoc :first? false)
              (when (and first? (not= id :bitfield)) (swap! state assoc :known? true))
              (case id
                :choke (do (swap! state assoc :choked? true)
                           (piece/reset-requests! assembly) (recur {}))
                :unchoke (do (swap! state assoc :choked? false) (recur pending))
                :bitfield
                (do (when-not first? (b/fail "Duplicate or late peer bitfield"))
                    (bitfield/validate payload (:piece-count session))
                    (swap! state assoc :bits (aclone ^bytes payload) :known? true)
                    (recur pending))
                :have
                (let [have (peer/parse-have payload)]
                  (when (>= have (:piece-count session)) (b/fail "Peer have index out of range"))
                  (bitfield/set! (:bits @state) have)
                  (recur pending))
                :piece
                (let [{received-index :index :keys [begin data]} (peer/parse-piece payload)]
                  (if (and (= received-index index) (contains? pending begin))
                    (do (when-not (= (get pending begin) (alength ^bytes data))
                          (b/fail "Peer returned the wrong requested block length"))
                        (piece/store! assembly begin data)
                        (vreset! progress (+ (System/nanoTime) (* timeout-ms 1000000)))
                        (recur (dissoc pending begin)))
                    (recur pending)))
                (recur pending)))))))))

(defn- connect! [candidate meta peer-id options]
  (let [socket (Socket.)]
    (try
      (check-cancel! options)
      (.connect socket (InetSocketAddress. ^String (:host candidate) (int (:port candidate)))
                (int (min 10000 (:timeout-ms options))))
      (.setTcpNoDelay socket true)
      (let [remote (peer/handshake socket (:info-hash meta) peer-id)]
        (when (and (:peer-id candidate)
                   (not (Arrays/equals ^bytes (:peer-id candidate) ^bytes (:peer-id remote))))
          (b/fail "Peer ID does not match the tracker response")))
      (peer/write-message (.getOutputStream socket) {:id :interested})
      {:socket socket :piece-count (count (:pieces (:info meta)))
       :state (atom {:first? true :known? false :choked? true
                     :bits (bitfield/create (count (:pieces (:info meta))))})}
      (catch Exception e (.close socket) (throw e)))))

(defn download!
  "Write verified pieces through (write-at! byte-array offset). Never writes an unverified piece."
  ([meta write-at!] (download! meta write-at! {}))
  ([meta write-at! options]
   (metainfo/validate meta)
   (when-not (ifn? write-at!) (b/fail "Missing write-at! callback"))
   (let [options (merge {:timeout-ms 30000} options)
         timeout-ms (:timeout-ms options)
         total (metainfo/total-length (:info meta))
         trackers (metainfo/trackers meta)
         peer-id (or (:peer-id options) (new-peer-id))
         complete (atom #{}) downloaded (atom 0) attempted (atom #{})
         announced (atom []) failures (atom []) finished (atom false)
         request (fn [event numwant]
                   {:info-hash (:info-hash meta) :peer-id peer-id :port 6881 :uploaded 0
                    :downloaded @downloaded :left (- total @downloaded) :event event :numwant numwant})
         notify! (fn [event]
                   (doseq [url @announced]
                     (try (tracker/announce url (request event 0) (min 2000 timeout-ms))
                          (catch Exception _ nil))))]
     (when-not (and (integer? timeout-ms) (<= 1 timeout-ms Integer/MAX_VALUE))
       (b/fail "Invalid peer timeout"))
     (when-not (and (bytes? peer-id) (= 20 (alength ^bytes peer-id))) (b/fail "Peer ID must be 20 bytes"))
     (check-cancel! options)
     (try
       (when (and (pos? total) (empty? trackers)) (b/fail "Torrent has no trackers"))
       (doseq [url trackers :while (< @downloaded total)]
         (check-cancel! options)
         (let [response (try (let [response (tracker/announce url (request "started" 50) timeout-ms)]
                               (swap! announced conj url) response)
                             (catch Exception e (swap! failures conj (.getMessage e)) nil))]
           (doseq [candidate (:peers response)
                   :while (< @downloaded total)
                   :when (not (contains? @attempted (tracker/peer-address candidate)))]
             (check-cancel! options)
             (swap! attempted conj (tracker/peer-address candidate))
             (when-let [session (try (connect! candidate meta peer-id options)
                                     (catch Exception e (swap! failures conj (.getMessage e)) nil))]
               (with-open [_socket ^Socket (:socket session)]
                 (loop [index 0]
                   (when (< index (count (:pieces (:info meta))))
                     (if (contains? @complete index)
                       (recur (inc index))
                       (let [length (min (:piece-length (:info meta))
                                         (- total (* index (:piece-length (:info meta)))))
                             result (try {:data (receive-piece! session index
                                                                (nth (:pieces (:info meta)) index)
                                                                length options)}
                                         (catch Exception e {:error e}))]
                         (if-let [error (:error result)]
                           (do (check-cancel! options) (swap! failures conj (.getMessage ^Exception error)))
                           (do (when-let [data (:data result)]
                                 (write-at! data (* index (:piece-length (:info meta))))
                                 (swap! complete conj index)
                                 (swap! downloaded + (alength ^bytes data)))
                               (recur (inc index)))))))))))))
       (check-cancel! options)
       (when-not (= total @downloaded)
         (throw (ex-info (str "Downloaded " (count @complete) " of " (count (:pieces (:info meta))) " pieces"
                              (when (seq @failures) (str ": " (str/join ", " @failures))))
                         {:failures @failures :downloaded @downloaded})))
       (reset! finished true)
       (notify! "completed")
       {:bytes total :pieces (count @complete)}
       (finally (when-not @finished (notify! "stopped")))))))
