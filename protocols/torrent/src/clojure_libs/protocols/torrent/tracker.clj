(ns clojure-libs.protocols.torrent.tracker
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [java.net URI URLDecoder]
           [java.net.http HttpClient HttpClient$Redirect HttpClient$Version HttpRequest
            HttpResponse$BodyHandler HttpResponse$BodySubscriber HttpTimeoutException]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.time Duration]
           [java.util.concurrent CompletableFuture ExecutionException Flow$Subscription TimeUnit TimeoutException]))

(def max-peers 50)
(def max-response-size (* 4 1024 1024))

(def ^:private ^HttpClient http-client
  (-> (HttpClient/newBuilder)
      (.followRedirects HttpClient$Redirect/NEVER)
      (.version HttpClient$Version/HTTP_1_1)
      (.build)))

(defn percent-encode [^bytes data]
  (apply str (map #(format "%%%02X" (bit-and 255 %)) data)))

(defn peer-address [{:keys [host port]}]
  (str (if (str/includes? host ":") (str "[" host "]") host) ":" port))

(defn- nonnegative [n name]
  (when-not (and (integer? n) (<= 0 n Long/MAX_VALUE))
    (b/fail (str "Invalid announce " name)))
  n)

(defn announce-url
  [url {:keys [info-hash peer-id port uploaded downloaded left numwant event]
        :or {port 6881 uploaded 0 downloaded 0 left 0 numwant 50 event ""}}]
  (let [uri (URI. url)]
    (when-not (and (#{"http" "https"} (some-> (.getScheme uri) str/lower-case)) (.getHost uri)
                   (nil? (.getUserInfo uri)) (nil? (.getRawFragment uri)))
      (b/fail "Tracker URL must be an HTTP(S) URL without credentials or fragment"))
    (doseq [data [info-hash peer-id]]
      (when-not (and (bytes? data) (= 20 (alength ^bytes data)))
        (b/fail "Tracker info hash and peer ID must be 20 bytes")))
    (when-not (and (integer? port) (<= 1 port 65535)) (b/fail "Invalid announce port"))
    (doseq [[name n] [["uploaded" uploaded] ["downloaded" downloaded] ["left" left]]]
      (nonnegative n name))
    (when-not (and (integer? numwant) (<= -1 numwant Integer/MAX_VALUE))
      (b/fail "Invalid announce numwant"))
    (when-not (#{"" "started" "stopped" "completed"} event) (b/fail "Invalid announce event"))
    (let [parameters {"info_hash" (percent-encode info-hash) "peer_id" (percent-encode peer-id)
                      "port" (str port) "uploaded" (str uploaded) "downloaded" (str downloaded)
                      "left" (str left) "compact" "1" "numwant" (str numwant) "event" event}
          existing (remove (fn [item]
                             (contains? parameters (URLDecoder/decode
                                                    (first (str/split item #"=" 2))
                                                    StandardCharsets/UTF_8)))
                           (remove str/blank? (str/split (or (.getRawQuery uri) "") #"&")))
          query (concat existing
                        (for [[k v] (sort-by first parameters)
                              :when (and (not (and (= k "numwant") (= -1 numwant)))
                                         (not (and (= k "event") (= "" event))))]
                          (str k "=" v)))]
      (str (first (str/split url #"\?" 2)) "?" (str/join "&" query)))))

(defn- valid-peer [host port]
  (when-not (and (string? host) (not (str/blank? host))
                 (re-matches #"[A-Za-z0-9._:%-]+" host)
                 (integer? port) (<= 1 port 65535))
    (b/fail "Invalid tracker peer address"))
  {:host host :port port})

(defn parse-response [source]
  (let [d (:value (b/decode-document source max-response-size))]
    (when-not (map? d) (b/fail "Tracker response must be a dictionary"))
    (when-let [failure (b/lookup d "failure reason")]
      (b/fail (str "Tracker failure: " (b/text failure))))
    (let [number (fn [k required?]
                   (let [n (b/lookup d k)]
                     (when-not (or (and (not required?) (nil? n))
                                   (and (integer? n) (<= (if required? 1 0) n Integer/MAX_VALUE)))
                       (b/fail (str "Invalid tracker " k)))
                     (or n 0)))
          peers (b/lookup d "peers")
          decoded
          (cond
            (bytes? peers)
            (do (when-not (zero? (mod (alength ^bytes peers) 6))
                  (b/fail "Invalid compact tracker peer list length"))
                (mapv (fn [i]
                        (valid-peer (str/join "." (map #(bit-and 255 (aget ^bytes peers %))
                                                       (range i (+ i 4))))
                                    (+ (bit-shift-left (bit-and 255 (aget ^bytes peers (+ i 4))) 8)
                                       (bit-and 255 (aget ^bytes peers (+ i 5))))))
                      (range 0 (min (alength ^bytes peers) (* 6 max-peers)) 6)))
            (vector? peers)
            (mapv (fn [p]
                    (when-not (map? p) (b/fail "Tracker peer must be a dictionary"))
                    (let [id (b/lookup p "peer id")]
                      (when (and id (not (and (bytes? id) (= 20 (alength ^bytes id)))))
                        (b/fail "Invalid tracker peer ID"))
                      (cond-> (valid-peer (b/text (b/lookup p "ip")) (b/lookup p "port"))
                        id (assoc :peer-id id))))
                  (take max-peers peers))
            :else (b/fail "Tracker peers must be a compact string or list"))]
      {:peers decoded :interval (number "interval" true)
       :min-interval (number "min interval" false)
       :complete (number "complete" false) :incomplete (number "incomplete" false)
       :tracker-id (b/lookup d "tracker id")
       :warning (when-let [v (b/lookup d "warning message")] (b/text v))})))

(defn- bounded-body [status]
  (let [result (CompletableFuture.)
        out (ByteArrayOutputStream.)
        subscription (volatile! nil)]
    (reify HttpResponse$BodySubscriber
      (getBody [_] result)
      (onSubscribe [_ sub]
        (vreset! subscription sub)
        (if (<= 200 status 299)
          (.request ^Flow$Subscription sub Long/MAX_VALUE)
          (do (.completeExceptionally result (ex-info (str "Tracker HTTP status " status) {}))
              (.cancel ^Flow$Subscription sub))))
      (onNext [_ buffers]
        (try
          (doseq [^ByteBuffer buffer buffers :while (not (.isDone result))]
            (let [n (.remaining buffer)]
              (when (> (+ (.size out) n) max-response-size) (b/fail "Tracker response exceeds 4 MiB"))
              (let [data (byte-array n)]
                (.get buffer data)
                (.write out data 0 n))))
          (catch Exception e
            (.completeExceptionally result e)
            (.cancel ^Flow$Subscription @subscription))))
      (onError [_ error] (.completeExceptionally result error))
      (onComplete [_] (.complete result (.toByteArray out))))))

(defn announce
  ([url request] (announce url request 30000))
  ([url request timeout-ms]
   (when-not (and (integer? timeout-ms) (<= 1 timeout-ms Integer/MAX_VALUE))
     (b/fail "Invalid tracker timeout"))
   (let [deadline (+ (System/nanoTime) (* timeout-ms 1000000))
         request (-> (HttpRequest/newBuilder (URI. (announce-url url request)))
                     (.timeout (Duration/ofMillis timeout-ms))
                     (.GET) (.build))
         response (.sendAsync http-client request
                              (reify HttpResponse$BodyHandler
                                (apply [_ info] (bounded-body (.statusCode info)))))]
     (try
       (let [remaining (- deadline (System/nanoTime))]
         (when-not (pos? remaining) (throw (TimeoutException.)))
         (parse-response (.body (.get response remaining TimeUnit/NANOSECONDS))))
       (catch TimeoutException _
         (.cancel response true)
         (throw (HttpTimeoutException. "Tracker announce timed out")))
       (catch InterruptedException e
         (.cancel response true)
         (.interrupt (Thread/currentThread))
         (throw e))
       (catch ExecutionException e (throw (.getCause e)))))))
