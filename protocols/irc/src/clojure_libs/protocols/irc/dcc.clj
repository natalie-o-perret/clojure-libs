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
           [java.nio.file Files LinkOption OpenOption Path StandardOpenOption]))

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
      (when (and (zero? port) (not (and token (pos? token))))
        (throw (ex-info "Passive DCC needs a token" {})))
      {:filename filename :address (ipv4 ip) :port port
       :size (if size (number! size 4294967295) -1) :token token :passive? (zero? port)})))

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
    {:command command :filename filename :port (number! port 65535) :offset (number! offset 4294967295)
     :token (when token (number! token 4294967295))}))

(defn format-resume [{:keys [command filename port offset token]}]
  (let [wire (str command " " (quoted-name filename) " " port " " offset (when token (str " " token)))]
    (parse-resume wire) wire))

(defn public-address? [^InetAddress address]
  (let [octets (mapv #(bit-and % 255) (.getAddress address))]
    (and (not (or (.isAnyLocalAddress address) (.isLoopbackAddress address) (.isLinkLocalAddress address)
                  (.isSiteLocalAddress address) (.isMulticastAddress address)))
         (not (and (= 100 (first octets)) (<= 64 (second octets) 127)))
         (< (first octets) 224))))

(defn- session [filename size offset]
  {:filename filename :size size :state (atom {:status :pending :transferred offset}) :done (promise)
   :socket (atom nil) :listener (atom nil) :thread (atom nil)})

(defn cancel! [session]
  (swap! (:state session) #(if (#{:completed :failed} (:status %)) % (assoc % :status :cancelled)))
  (when-let [^Socket socket @(:socket session)] (.close socket))
  (when-let [^ServerSocket listener @(:listener session)] (.close listener))
  (when-let [^Thread thread @(:thread session)] (.interrupt thread))
  nil)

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
                                 (swap! (:state session) #(if (= :cancelled (:status %)) % (assoc % :status :active)))
                                 (f)
                                 (swap! (:state session) #(if (= :cancelled (:status %)) % (assoc % :status :completed)))
                                 (catch Exception e
                                   (swap! (:state session) #(if (= :cancelled (:status %)) % (assoc % :status :failed :error e))))
                                 (finally
                                   (when-let [^Socket socket @(:socket session)] (.close socket))
                                   (when-let [^ServerSocket listener @(:listener session)] (.close listener))
                                   (deliver (:done session) @(:state session)))))))
  session)

(defn- check-cancelled! [session]
  (when (= :cancelled (:status @(:state session))) (throw (ex-info "DCC cancelled" {}))))

(defn receive!
  "Receive an explicitly accepted offer. Never overwrite an existing file without an explicit resume offset."
  [offer destination {:keys [offset max-bytes timeout-ms allow-address?]
                      :or {offset 0 max-bytes 1073741824 timeout-ms 10000 allow-address? public-address?}}]
  (when-not (<= 1 timeout-ms Integer/MAX_VALUE) (throw (ex-info "Invalid DCC timeout" {})))
  (let [{:keys [filename address port size passive?]} (parse-send (format-send offer))
        _ (when passive? (throw (ex-info "Passive DCC transfer negotiation is not ported" {})))
        _ (when-not (and (allow-address? address) (<= 0 offset max-bytes 4294967295)
                         (or (= size -1) (<= offset size max-bytes)))
            (throw (ex-info "DCC address or size rejected by policy" {})))
        ^Path path (.resolve (.toPath (io/file destination)) ^String (filename! filename))
        _ (when (and (pos? offset) (not (Files/isRegularFile path (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))))
            (throw (ex-info "Resume requires an existing regular file" {})))
        options (if (pos? offset) [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]
                    [StandardOpenOption/WRITE StandardOpenOption/CREATE_NEW])
        channel (FileChannel/open path (into-array OpenOption options))
        session (session filename size offset)]
    (when (and (pos? offset) (not= offset (.size channel)))
      (.close channel) (throw (ex-info "Resume offset does not match local file size" {})))
    (run! session
          (fn []
            (with-open [channel channel socket (Socket.)]
              (reset! (:socket session) socket)
              (check-cancelled! session)
              (.connect socket (InetSocketAddress. ^InetAddress address (int port)) (int timeout-ms))
              (.setSoTimeout socket (int timeout-ms))
              (.position channel offset)
              (let [in (.getInputStream socket) out (DataOutputStream. (.getOutputStream socket)) buf (byte-array 16384)]
                (loop [total offset]
                  (check-cancelled! session)
                  (let [n (.read in buf)]
                    (if (= n -1)
                      (when (and (not= size -1) (not= size total)) (throw (EOFException. "Truncated DCC file")))
                      (let [total (+ total n)]
                        (when (or (> total max-bytes) (and (not= size -1) (> total size)))
                          (throw (ex-info "DCC sender exceeded advertised size" {})))
                        (let [buffer (ByteBuffer/wrap buf 0 n)]
                          (while (.hasRemaining buffer) (.write channel buffer)))
                        (swap! (:state session) assoc :transferred total)
                        (.writeInt out (unchecked-int total)) (.flush out)
                        (recur total)))))))))))

(defn send!
  "Offer a file over active DCC. The caller must send the returned :offer as CTCP DCC."
  [filename {:keys [bind port offset timeout-ms advertise-address]
             :or {bind "127.0.0.1" port 0 offset 0 timeout-ms 10000}}]
  (when-not (and (<= 1 timeout-ms Integer/MAX_VALUE) (<= 0 port 65535))
    (throw (ex-info "Invalid DCC listener or timeout" {})))
  (let [file (io/file filename) size (.length file)
        _ (when-not (and (.isFile file) (<= 0 offset size 4294967295))
            (throw (ex-info "Invalid DCC source or offset" {})))
        filename (.getName file) _ (filename! filename)
        listener (ServerSocket.)
        _ (try
            (.bind listener (InetSocketAddress. ^String bind (int port)))
            (.setSoTimeout listener (int timeout-ms))
            (catch Exception e (.close listener) (throw e)))
        session (session filename size offset)
        address (or advertise-address (.getInetAddress listener))
        offer {:filename filename :address address :port (.getLocalPort listener) :size size :passive? false}]
    (try
      (format-send offer)
      (reset! (:listener session) listener)
      (assoc (run! session
                   (fn []
                     (with-open [socket (.accept listener) in (io/input-stream file)]
                       (reset! (:socket session) socket)
                       (check-cancelled! session)
                       (.setSoTimeout socket (int timeout-ms))
                       (.skipNBytes in offset)
                       (let [out (.getOutputStream socket) ack (DataInputStream. (.getInputStream socket)) buf (byte-array 16384)]
                         (loop [total offset previous-ack offset]
                           (check-cancelled! session)
                           (when (< total size)
                             (let [n (.read in buf 0 (int (min (alength buf) (- size total))))]
                               (when (= n -1) (throw (EOFException. "DCC source changed during transfer")))
                               (.write out buf 0 n) (.flush out)
                               (let [total (+ total n)
                                     confirmed (loop [previous previous-ack]
                                                 (let [received (Integer/toUnsignedLong (.readInt ack))]
                                                   (when-not (< previous received (inc total))
                                                     (throw (ex-info "Invalid DCC acknowledgement" {})))
                                                   (if (= received total) received (recur received))))]
                                 (swap! (:state session) assoc :transferred total)
                                 (recur total confirmed)))))))))
             :offer offer :ctcp (encode-ctcp "DCC" (format-send offer)))
      (catch Exception e (.close listener) (throw e)))))
