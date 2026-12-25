(ns clojure-libs.protocols.irc.dcc
  (:refer-clojure :exclude [run!])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.io DataInputStream DataOutputStream EOFException]
           [java.net InetAddress InetSocketAddress ServerSocket Socket]
           [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file Files LinkOption OpenOption Path StandardOpenOption]
           [java.util.concurrent.atomic AtomicLong]))

(defn encode-ctcp [command args]
  (when-not (and (re-matches #"[A-Za-z]+" command) (string? args)
                 (not (re-find #"[\x00\x01\r\n]" args)))
    (throw (ex-info "Invalid CTCP" {})))
  (str "\u0001" (message/upper-case command) (when (seq args) (str " " args)) "\u0001"))

(defn decode-ctcp [text]
  (when (and (string? text) (<= 2 (count text))
             (str/starts-with? text "\u0001") (str/ends-with? text "\u0001"))
    (let [[command args] (str/split (subs text 1 (dec (count text))) #" " 2)]
      (when (and (re-matches #"[A-Za-z]+" command) (not (re-find #"[\x00\x01\r\n]" (or args ""))))
        {:command (message/upper-case command) :args (or args "")}))))

(defn- filename! [filename]
  (when (or (empty? filename) (#{"." ".."} filename) (> (message/utf8-size filename) 255)
            (re-find #"[\x00-\x1f\x7f/\\\"]" filename))
    (throw (ex-info "Unsafe DCC filename" {})))
  filename)

(defn- number! [s maximum]
  (when-not (and s (re-matches #"[0-9]{1,19}" s)) (throw (ex-info "Invalid DCC number" {})))
  (let [n (try (Long/parseLong s) (catch NumberFormatException _ -1))]
    (when-not (<= 0 n maximum) (throw (ex-info "DCC number out of range" {}))) n))

(defn- parse-fields [args]
  (let [[_ quoted unquoted rest] (re-matches #"(?:\"([^\"]+)\"|([^\s\"]+))\s+(.+)" args)]
    (when-not rest (throw (ex-info "Malformed DCC arguments" {})))
    [(filename! (or quoted unquoted)) (str/split rest #"\s+")]))

(defn- ipv4 [s]
  (let [octets (if (re-matches #"[0-9]+" s)
                 (let [n (number! s 4294967295)] (mapv #(bit-and 255 (unsigned-bit-shift-right n %)) [24 16 8 0]))
                 (let [parts (str/split s #"\." -1)]
                   (when-not (= 4 (count parts)) (throw (ex-info "DCC requires a literal IPv4 address" {})))
                   (mapv #(number! % 255) parts)))]
    (InetAddress/getByAddress (byte-array (map unchecked-byte octets)))))

(defn parse-send [args]
  (let [args (str/replace args #"^SEND " "") [filename fields] (parse-fields args)
        [ip port size token] fields]
    (when-not (<= 2 (count fields) 4) (throw (ex-info "Malformed DCC SEND" {})))
    (let [port (number! port 65535) token (when token (number! token 4294967295))]
      (when (= 0 token) (throw (ex-info "DCC token must be nonzero" {})))
      (when (and (zero? port) (not (and token (pos? token))))
        (throw (ex-info "Passive DCC needs a token" {})))
      {:filename filename :address (ipv4 ip) :port port
       :size (if size (number! size Long/MAX_VALUE) -1) :token token :passive? (zero? port)})))

(defn- quoted-name [filename]
  (filename! filename)
  (if (str/includes? filename " ") (str "\"" filename "\"") filename))

(defn format-send [{:keys [filename address port size token]}]
  (when (and token (or (nil? size) (= size -1)))
    (throw (ex-info "A passive token requires an explicit DCC size" {})))
  (let [^InetAddress address (if (string? address) (ipv4 address) address)
        _ (when-not (= 4 (alength (.getAddress address))) (throw (ex-info "DCC requires IPv4" {})))
        ip (reduce #(bit-or (bit-shift-left %1 8) (bit-and %2 255)) 0 (.getAddress address))
        wire (str "SEND " (quoted-name filename) " " ip " " port
                  (when (and (some? size) (not= size -1)) (str " " size))
                  (when token (str " " token)))]
    (parse-send wire)
    wire))

(defn parse-resume [args]
  (let [[_ command rest] (re-matches #"(RESUME|ACCEPT) (.+)" args)
        [filename fields] (parse-fields (or rest ""))
        [port offset token] fields]
    (when-not (<= 2 (count fields) 3) (throw (ex-info "Malformed DCC resume" {})))
    (let [port (number! port 65535) token (when token (number! token 4294967295))]
      (when (= 0 token) (throw (ex-info "DCC token must be nonzero" {})))
      (when (and (zero? port) (not (and token (pos? token))))
        (throw (ex-info "Passive DCC resume needs a token" {})))
      {:command command :filename filename :port port :offset (number! offset Long/MAX_VALUE) :token token})))

(defn format-resume [{:keys [command filename port offset token]}]
  (let [wire (str command " " (quoted-name filename) " " port " " offset (when token (str " " token)))]
    (parse-resume wire) wire))

(defn public-address? [^InetAddress address]
  (let [octets (mapv #(bit-and % 255) (.getAddress address))]
    (and (not (or (.isAnyLocalAddress address) (.isLoopbackAddress address) (.isLinkLocalAddress address)
                  (.isSiteLocalAddress address) (.isMulticastAddress address)))
         (not (and (= 100 (first octets)) (<= 64 (second octets) 127)))
         (< (first octets) 224))))

(defn manager
  "Owns pending negotiations and bounds concurrent sessions. Use one per IRC connection."
  ([] (manager 32))
  ([limit]
   (when-not (and (integer? limit) (<= 1 limit 100)) (throw (ex-info "Invalid DCC session limit" {})))
   {:sessions (atom {}) :next-id (AtomicLong.) :lock (Object.) :limit limit}))

(defonce ^:private default-manager (manager))
(defonce ^:private next-token (AtomicLong.))

(defn sessions [manager] (vec (vals @(:sessions manager))))
(defn get-session [manager id] (get @(:sessions manager) id))

(defn- negotiation-options! [{:keys [peer local-nick send-message! origin]}]
  (when-not (and (message/valid-nick? peer) (message/valid-nick? local-nick) (ifn? send-message!)
                 (or (nil? origin) (and (map? origin) (message/valid-nick? (:nick origin))
                                        (= (message/casefold peer) (message/casefold (:nick origin))))))
    (throw (ex-info "DCC negotiation requires :peer, :local-nick and :send-message!" {}))))

(defn- session [offer direction offset options]
  (let [manager (get options :manager default-manager)]
    {:id (.incrementAndGet ^AtomicLong (:next-id manager)) :manager manager
     :filename (:filename offer) :size (:size offer) :offer offer :direction direction :options options
     :origin (atom (:origin options)) :response (promise)
     :state (atom {:status :pending :phase :offered :transferred offset :offset offset}) :done (promise)
     :socket (atom nil) :listener (atom nil) :thread (atom nil)}))

(defn- ownership [session]
  (when-let [peer (get-in session [:options :peer])]
    (let [{:keys [filename port token]} (:offer session)]
      [(:direction session) (message/casefold peer) (if token [:token token] [:active port filename])])))

(defn- register! [session]
  (let [manager (:manager session) claim (ownership session)]
    (locking (:lock manager)
      (when (>= (count @(:sessions manager)) (:limit manager)) (throw (ex-info "No free DCC slots" {})))
      (when (and claim (some #(= claim (ownership %)) (sessions manager)))
        (throw (ex-info "DCC negotiation is already owned by another session" {})))
      (swap! (:sessions manager) assoc (:id session) session)))
  session)

(defn cancel! [session]
  (swap! (:state session) #(if (#{:completed :failed} (:status %)) % (assoc % :status :cancelled)))
  (when-let [^Socket socket @(:socket session)] (.close socket))
  (when-let [^ServerSocket listener @(:listener session)] (.close listener))
  (when-let [^Thread thread @(:thread session)] (.interrupt thread))
  (deliver (:response session) :cancelled)
  nil)

(defn close! [manager] (doseq [session (sessions manager)] (cancel! session)))

(defn await!
  ([session] (await! session 60000))
  ([session timeout-ms]
   (let [result (deref (:done session) timeout-ms ::timeout)]
     (cond (= result ::timeout) (throw (ex-info "DCC wait timed out" {}))
           (= :cancelled (:status result)) (throw (ex-info "DCC cancelled" {}))
           (:error result) (throw (:error result))
           :else result))))

(defn- run! [session f]
  (reset! (:thread session)
          (transport/thread! "irc-dcc"
                             (fn []
                               (try
                                 (f)
                                 (swap! (:state session) #(if (= :cancelled (:status %)) % (assoc % :status :completed)))
                                 (catch Exception e
                                   (swap! (:state session) #(if (= :cancelled (:status %)) % (assoc % :status :failed :error e))))
                                 (finally
                                   (when-let [^Socket socket @(:socket session)] (.close socket))
                                   (when-let [^ServerSocket listener @(:listener session)] (.close listener))
                                   (swap! (:sessions (:manager session)) dissoc (:id session))
                                   (deliver (:done session) @(:state session)))))))
  session)

(defn- check-cancelled! [session]
  (when (= :cancelled (:status @(:state session))) (throw (ex-info "DCC cancelled" {}))))

(defn- options! [options]
  (let [options (merge {:bind "127.0.0.1" :port 0 :offset 0 :timeout-ms 10000
                        :max-bytes 1073741824 :allow-address? public-address?} options)]
    (when-not (and (every? integer? (map options [:port :offset :timeout-ms :max-bytes]))
                   (<= 0 (:port options) 65535) (<= 1 (:timeout-ms options) Integer/MAX_VALUE)
                   (<= 0 (:offset options) Long/MAX_VALUE) (<= 0 (:max-bytes options) Long/MAX_VALUE)
                   (ifn? (:allow-address? options)))
      (throw (ex-info "Invalid DCC options" {})))
    (when (or (:peer options) (:send-message! options)) (negotiation-options! options))
    options))

(defn- send-wire! [session wire]
  ((get-in session [:options :send-message!])
   (message/message "PRIVMSG" (get-in session [:options :peer]) (encode-ctcp "DCC" wire))))

(defn- response! [session]
  (let [response (deref (:response session) (get-in session [:options :timeout-ms]) ::timeout)]
    (check-cancelled! session)
    (when (= ::timeout response) (throw (ex-info "DCC negotiation timed out" {})))
    response))

(defn- listen! [session]
  (let [{:keys [bind port timeout-ms]} (:options session) listener (ServerSocket.)]
    (reset! (:listener session) listener)
    (try
      (check-cancelled! session)
      (.bind listener (InetSocketAddress. ^String bind (int port)))
      (.setSoTimeout listener (int timeout-ms))
      listener
      (catch Exception e (.close listener) (throw e)))))

(defn- listener-offer [session ^ServerSocket listener]
  (let [address (or (get-in session [:options :advertise-address]) (.getInetAddress listener))]
    (parse-send (format-send (assoc (:offer session) :address address :port (.getLocalPort listener))))))

(defn- dial! [session address port]
  (when-not ((get-in session [:options :allow-address?]) address)
    (throw (ex-info "DCC address rejected by policy" {})))
  (let [socket (Socket.) timeout-ms (get-in session [:options :timeout-ms])]
    (reset! (:socket session) socket)
    (check-cancelled! session)
    (.connect socket (InetSocketAddress. ^InetAddress address (int port)) (int timeout-ms))
    socket))

(defn- connected! [session ^Socket socket]
  (reset! (:socket session) socket)
  (locking (:lock (:manager session))
    (check-cancelled! session)
    (.setSoTimeout socket (int (get-in session [:options :timeout-ms])))
    (swap! (:state session) assoc :status :active :phase :transferring)
    (:offset @(:state session))))

(defn- same-origin? [session msg]
  (let [{:keys [peer local-nick]} (:options session) prefix (:prefix msg) origin @(:origin session)]
    (and peer (#{"PRIVMSG" "NOTICE"} (:command msg)) (= 2 (count (:params msg)))
         (= (message/casefold peer) (message/casefold (get prefix :nick "")))
         (= (message/casefold local-nick) (message/casefold (message/param msg 0)))
         (or (nil? origin) (= (dissoc origin :nick) (dissoc prefix :nick))))))

(defn- matching? [session msg response]
  (let [offer (:offer session) state @(:state session) command (:command response)]
    (and (= :pending (:status state)) (same-origin? session msg)
         (= (:filename offer) (:filename response)) (= (:token offer) (:token response))
         (case command
           "RESUME" (and (= :send (:direction session)) (= :offered (:phase state))
                         (not (:resume-accepted? state)) (= (:port offer) (:port response))
                         (<= 0 (:offset response) (:size offer)))
           "ACCEPT" (and (= :receive (:direction session)) (= :resume (:phase state))
                         (= (:port offer) (:port response)) (= (:offset state) (:offset response)))
           "SEND" (and (= :send (:direction session)) (:passive? offer) (= :offered (:phase state))
                       (pos? (:port response)) (= (:size offer) (:size response))
                       ((get-in session [:options :allow-address?]) (:address response)))
           false))))

(defn handle-message!
  "Routes only matching, explicitly owned DCC responses. Unsolicited SEND offers do nothing."
  [manager msg]
  (when-let [ctcp (decode-ctcp (message/trailing msg))]
    (when (= "DCC" (:command ctcp))
      (let [response (try
                       (cond
                         (str/starts-with? (:args ctcp) "SEND ") (assoc (parse-send (:args ctcp)) :command "SEND")
                         (re-find #"^(RESUME|ACCEPT) " (:args ctcp)) (parse-resume (:args ctcp)))
                       (catch clojure.lang.ExceptionInfo _ nil))]
        (when response
          (locking (:lock manager)
            (when-let [session (first (filter #(matching? % msg response) (sessions manager)))]
              (when-not @(:origin session) (reset! (:origin session) (:prefix msg)))
              (case (:command response)
                "RESUME" (do
                           (swap! (:state session) assoc :offset (:offset response) :transferred (:offset response)
                                  :resume-accepted? true)
                           (send-wire! session (format-resume (assoc response :command "ACCEPT"))))
                "ACCEPT" (do (swap! (:state session) assoc :phase :accepted) (deliver (:response session) response))
                "SEND" (do (swap! (:state session) assoc :phase :connecting) (deliver (:response session) response)))
              true)))))))

(defn- receive-bytes! [session ^FileChannel channel ^Socket socket]
  (let [offset (connected! session socket) size (:size session)
        max-bytes (get-in session [:options :max-bytes])
        in (.getInputStream socket) out (DataOutputStream. (.getOutputStream socket)) buf (byte-array 16384)]
    (.position channel offset)
    (loop [total offset]
      (check-cancelled! session)
      (let [n (.read in buf)]
        (if (= n -1)
          (when (and (not= size -1) (not= size total)) (throw (EOFException. "Truncated DCC file")))
          (do
            (when (or (> n (- max-bytes total)) (and (not= size -1) (> n (- size total))))
              (throw (ex-info "DCC sender exceeded advertised size" {})))
            (let [buffer (ByteBuffer/wrap buf 0 n) total (+ total n)]
              (while (.hasRemaining buffer) (.write channel buffer))
              (swap! (:state session) assoc :transferred total)
              (.writeInt out (unchecked-int total)) (.flush out)
              (recur total))))))))

(defn receive!
  "Explicitly accept SEND. :offset resumes only an exact local prefix. Negotiated resume and
   passive receives need :peer, :local-nick, :send-message! and routing through handle-message!."
  [offer destination options]
  (let [{:keys [offset max-bytes allow-address?] :as options} (options! options)
        {:keys [filename address port size passive?] :as offer} (parse-send (format-send offer))
        _ (when (or passive? (and (pos? offset) (:send-message! options))) (negotiation-options! options))
        _ (when-not (and (allow-address? address) (<= offset max-bytes)
                         (or (= size -1) (<= offset size max-bytes)))
            (throw (ex-info "DCC address or size rejected by policy" {})))
        ^Path directory (.toPath (io/file destination))
        _ (when-not (Files/isDirectory directory (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
            (throw (ex-info "DCC destination must be a non-symlink directory" {})))
        ^Path path (.resolve directory ^String filename)
        _ (when (and (pos? offset) (not (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))))
            (throw (ex-info "Resume requires an existing regular file" {})))
        session (session offer :receive offset options)
        _ (register! session)]
    (try
      (let [open-options (if (pos? offset) [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]
                             [StandardOpenOption/WRITE StandardOpenOption/CREATE_NEW])
            channel (FileChannel/open path (into-array OpenOption open-options))]
        (try
          (when (and (pos? offset) (not= offset (.size channel)))
            (throw (ex-info "Resume offset does not match local file size" {})))
          (run! session
                (fn []
                  (with-open [channel channel]
                    (check-cancelled! session)
                    (when (and (pos? offset) (:send-message! options))
                      (swap! (:state session) assoc :phase :resume)
                      (send-wire! session (format-resume (assoc offer :command "RESUME" :offset offset)))
                      (response! session))
                    (if passive?
                      (let [listener (listen! session) response (listener-offer session listener)]
                        (swap! (:state session) assoc :phase :listening)
                        (send-wire! session (format-send response))
                        (with-open [socket (.accept ^ServerSocket listener)] (receive-bytes! session channel socket)))
                      (with-open [socket (dial! session address port)] (receive-bytes! session channel socket))))))
          (catch Exception e (.close channel) (throw e))))
      (catch Exception e
        (swap! (:sessions (:manager session)) dissoc (:id session))
        (throw e)))))

(defn- send-bytes! [session ^FileChannel channel ^Socket socket]
  (let [offset (connected! session socket) size (:size session)
        out (.getOutputStream socket) ack (DataInputStream. (.getInputStream socket)) buf (byte-array 16384)]
    (.position channel offset)
    (loop [total offset previous-ack offset]
      (check-cancelled! session)
      (when (< total size)
        (let [n (.read channel (ByteBuffer/wrap buf 0 (int (min (alength buf) (- size total)))))]
          (when (= n -1) (throw (EOFException. "DCC source changed during transfer")))
          (.write out buf 0 n) (.flush out)
          (let [total (+ total n)
                confirmed (loop [previous previous-ack]
                            (let [raw (Integer/toUnsignedLong (.readInt ack))
                                  delta (bit-and (- raw (bit-and previous 4294967295)) 4294967295)]
                              (when-not (<= 1 delta (- total previous))
                                (throw (ex-info "Invalid DCC acknowledgement" {})))
                              (let [received (+ previous delta)]
                                (if (= received total) received (recur received)))))]
            (swap! (:state session) assoc :transferred total)
            (recur total confirmed)))))))

(defn send!
  "Offer a file. Send returned :ctcp to the intended peer. :passive? uses a unique token and
   requires :peer, :local-nick, :send-message! and routing through handle-message!."
  [filename options]
  (let [{:keys [offset passive? advertise-address] :as options} (options! options)
        _ (when passive? (negotiation-options! options))
        file (io/file filename) path (.toPath file)
        _ (when-not (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
            (throw (ex-info "DCC source must be a regular non-symlink file" {})))
        channel (FileChannel/open path (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))]
    (try
      (let [size (.size channel)
            _ (when-not (<= offset size) (throw (ex-info "Invalid DCC source offset" {})))
            token (when passive?
                    (or (:token options) (inc (mod (.getAndIncrement next-token) 4294967295))))
            offer {:filename (filename! (.getName file)) :size size :port 0
                   :address (or advertise-address "127.0.0.1") :token token}
            session (session offer :send offset options)]
        (try
          (let [offer (if passive? (parse-send (format-send offer)) (listener-offer session (listen! session)))
                session (assoc session :offer offer :ctcp (encode-ctcp "DCC" (format-send offer)))]
            (register! session)
            (run! session
                  (fn []
                    (with-open [channel channel]
                      (check-cancelled! session)
                      (with-open [socket (if passive?
                                           (let [{:keys [address port]} (response! session)] (dial! session address port))
                                           (.accept ^ServerSocket @(:listener session)))]
                        (send-bytes! session channel socket)))))
            session)
          (catch Exception e
            (when-let [^ServerSocket listener @(:listener session)] (.close listener))
            (swap! (:sessions (:manager session)) dissoc (:id session))
            (throw e))))
      (catch Exception e (.close channel) (throw e)))))
