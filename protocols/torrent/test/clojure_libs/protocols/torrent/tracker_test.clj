(ns ^{:clj-kondo/config '{:lint-as {clojure-libs.protocols.torrent.fixture/with-fixture clojure.core/let}}}
 clojure-libs.protocols.torrent.tracker-test
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.download :as download]
            [clojure-libs.protocols.torrent.fixture :as fixture]
            [clojure-libs.protocols.torrent.tracker :as tracker]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io BufferedReader InputStreamReader]
           [java.net InetSocketAddress ServerSocket Socket SocketException URI]
           [java.util.concurrent Executors TimeUnit]))

(def request {:info-hash (byte-array (map unchecked-byte [0 32 43 37 38 61 255 128 9 10 1 2 3 4 5 6 7 8 9 10]))
              :peer-id (byte-array (map unchecked-byte (range 240 260)))
              :port 6881 :uploaded 5 :downloaded 7 :left 11 :event "started" :numwant 50})

(defn query-map [url]
  (into {} (map #(str/split % #"=" 2) (str/split (.getRawQuery (URI. url)) #"&"))))

(deftest raw-byte-percent-encoding
  (is (str/starts-with? (tracker/announce-url "HTTP://localhost/" request) "HTTP://localhost/"))
  (let [url (tracker/announce-url "http://127.0.0.1/announce?token=a%2Bb&info_hash=bad&event=bad&%70ort=1" request)
        query (query-map url)]
    (is (= "%00%20%2B%25%26%3D%FF%80%09%0A%01%02%03%04%05%06%07%08%09%0A" (get query "info_hash")))
    (is (= 60 (count (get query "peer_id"))))
    (is (= "a%2Bb" (get query "token")))
    (is (= "6881" (get query "port")))
    (is (= "started" (get query "event")))
    (is (not (str/includes? url "+")))
    (is (not (str/includes? url "%70ort"))))
  (let [query (query-map (tracker/announce-url "http://localhost/" (assoc request :event "" :numwant -1)))]
    (is (not (contains? query "event")))
    (is (not (contains? query "numwant")))))

(deftest tracker-response-forms
  (let [response (tracker/parse-response (b/encode {"interval" 900 "min interval" 60 "complete" 2 "incomplete" 3
                                                    "tracker id" (byte-array [(unchecked-byte 255)])
                                                    "peers" (byte-array (map unchecked-byte [1 2 3 4 26 225 5 6 7 8 200 213]))}))]
    (is (= [{:host "1.2.3.4" :port 6881} {:host "5.6.7.8" :port 51413}] (:peers response)))
    (is (= [900 60 2 3] ((juxt :interval :min-interval :complete :incomplete) response)))
    (is (= [-1] (vec (:tracker-id response)))))
  (let [peers (mapv (fn [n] {"ip" "peer.example.com" "port" (+ 6000 n)}) (range 51))
        response (tracker/parse-response (b/encode {"interval" 60 "peers" peers}))]
    (is (= 50 (count (:peers response))))
    (is (= "peer.example.com:6000" (tracker/peer-address (first (:peers response))))))
  (is (= "[::1]:6881" (tracker/peer-address {:host "::1" :port 6881})))
  (let [id (byte-array (range 20))
        response (tracker/parse-response
                  (b/encode {"interval" 60 "peers" [{"ip" "localhost" "port" 6881 "peer id" id}]}))]
    (is (= (seq id) (seq (:peer-id (first (:peers response)))))))
  (fixture/with-fixture [service ["hello" {:list-peers? true}]]
    (let [response (tracker/announce (:url service) request)]
      (is (= [{:host "127.0.0.1" :port (:port service)}] (:peers response)))
      (is (= 1 (count @(:queries service))))
      (is (str/includes? (first @(:queries service)) (str "info_hash=" (tracker/percent-encode (:info-hash request))))))))

(deftest tracker-errors-and-limits
  (doseq [url ["://invalid" "udp://localhost:80/" "file:///tmp/x" "http://u:p@localhost/" "http://localhost/#fragment"]]
    (is (thrown? Exception (tracker/announce-url url request))))
  (doseq [change [{:info-hash (byte-array 19)} {:peer-id (byte-array 21)} {:port 0} {:port 65536}
                  {:uploaded -1} {:downloaded "1"} {:left -1} {:numwant -2} {:event "other"}]]
    (is (thrown? Exception (tracker/announce-url "http://localhost/" (merge request change)))))
  (doseq [response [{"failure reason" "not found"} {"interval" 0 "peers" ""} {"interval" "60" "peers" ""}
                    {"interval" 60 "peers" "abcde"} {"interval" 60 "peers" (byte-array 6)}
                    {"interval" 60 "peers" 1} {"interval" 60} {"peers" ""}
                    {"interval" 60 "peers" [{"ip" "localhost" "port" 0}]}
                    {"interval" 60 "peers" [{"ip" "localhost" "port" 65536}]}
                    {"interval" 60 "peers" ["bad"]} {"interval" 60 "complete" -1 "peers" ""}]]
    (is (thrown? Exception (tracker/parse-response (b/encode response)))))
  (is (thrown? Exception (tracker/parse-response (byte-array (inc tracker/max-response-size)))))
  (is (thrown? Exception (tracker/parse-response "de0:")))
  (fixture/with-fixture [service ["hello" {:tracker-status 503}]]
    (is (thrown-with-msg? Exception #"503" (tracker/announce (:url service) request))))
  (fixture/with-fixture [service ["hello" {:tracker-body (b/encode {"failure reason" "not registered"})}]]
    (is (thrown-with-msg? Exception #"not registered" (tracker/announce (:url service) request))))
  (fixture/with-fixture [service ["hello" {:tracker-body (byte-array (inc tracker/max-response-size))}]]
    (is (thrown-with-msg? Exception #"exceeds 4 MiB" (tracker/announce (:url service) request 2000)))))

(defn slow-http-response [phase]
  (let [listener (doto (ServerSocket.) (.bind (InetSocketAddress. "127.0.0.1" 0)))
        executor (Executors/newSingleThreadExecutor)
        socket (atom nil) sent (atom 0) finished (promise)
        body (b/encode {"interval" 60 "peers" ""})
        headers (b/bytes (str "HTTP/1.1 200 OK\r\nContent-Length: " (alength ^bytes body) "\r\nConnection: close\r\n\r\n"))
        slow (if (= phase :headers) headers body)]
    (.submit executor ^Runnable
             (fn []
               (try
                 (with-open [connection (.accept listener)]
                   (reset! socket connection)
                   (.setSoTimeout connection 2000)
                   (let [reader (BufferedReader. (InputStreamReader. (.getInputStream connection)))
                         out (.getOutputStream connection)]
                     (loop [] (when-not (str/blank? (.readLine reader)) (recur)))
                     (when (= phase :body) (.write out ^bytes headers) (.flush out))
                     (doseq [octet slow]
                       (.write out (bit-and 255 octet))
                       (.flush out)
                       (swap! sent inc)
                       (Thread/sleep 50))
                     (when (= phase :headers) (.write out ^bytes body) (.flush out))))
                 (catch SocketException _ nil)
                 (catch InterruptedException _ nil)
                 (finally (deliver finished true)))))
    {:url (str "http://127.0.0.1:" (.getLocalPort listener) "/announce")
     :sent sent :length (alength ^bytes slow) :finished finished
     :close! (fn []
               (.close listener)
               (when-let [connection @socket] (.close ^Socket connection))
               (.shutdownNow executor)
               (.awaitTermination executor 5 TimeUnit/SECONDS))}))

(deftest total-announce-deadline-includes-trickled-headers-and-body
  (fixture/with-fixture [warm ["warm" {}]]
    (tracker/announce (:url warm) request 2000))
  (doseq [phase [:headers :body]]
    (let [service (slow-http-response phase)
          start (System/nanoTime)]
      (try
        (is (thrown? Exception (tracker/announce (:url service) request 200)) (str phase))
        (is (< (/ (- (System/nanoTime) start) 1000000) 800) (str phase))
        (is (< 0 @(:sent service) (:length service)) (str phase))
        (is (deref (:finished service) 1000 false) (str phase))
        (finally (is ((:close! service))))))))

(deftest trickled-tracker-times-out-and-fails-over
  (let [slow (slow-http-response :body)]
    (try
      (fixture/with-fixture [good ["retry" {}]]
        (let [meta (assoc (:meta good) :announce (:url slow) :announce-list [[(:url good)]])
              data (byte-array 5)
              start (System/nanoTime)
              result (download/download! meta
                                         (fn [^bytes block offset] (System/arraycopy block 0 data offset (alength block)))
                                         {:timeout-ms 200})]
          (is (= 5 (:bytes result)))
          (is (= "retry" (b/text data)))
          (is (< (/ (- (System/nanoTime) start) 1000000) 800))
          (is (deref (:finished slow) 1000 false))))
      (finally (is ((:close! slow)))))))

(deftest interrupt-cancels-tracker-response-and-restores-interrupt-status
  (let [service (slow-http-response :body)
        result (promise)
        worker (Thread. ^Runnable
                (fn []
                  (try (tracker/announce (:url service) request 5000)
                       (deliver result :unexpected-success)
                       (catch InterruptedException _
                         (deliver result (.isInterrupted (Thread/currentThread)))))))]
    (.setDaemon worker true)
    (try
      (.start worker)
      (loop [remaining 200]
        (when (and (pos? remaining) (zero? @(:sent service)))
          (Thread/sleep 10)
          (recur (dec remaining))))
      (is (pos? @(:sent service)))
      (.interrupt worker)
      (.join worker 1000)
      (is (not (.isAlive worker)))
      (is (true? (deref result 1000 nil)))
      (is (deref (:finished service) 1000 false))
      (finally
        (.interrupt worker)
        (is ((:close! service)))
        (.join worker 2000)))))
