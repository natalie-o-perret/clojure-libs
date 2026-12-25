(ns clojure-libs.protocols.irc.transport
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.irc.message :as message])
  (:import [java.io ByteArrayOutputStream BufferedInputStream EOFException InputStream]
           [java.net InetSocketAddress ServerSocket Socket SocketException]
           [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.security KeyStore]
           [java.util.concurrent ArrayBlockingQueue]
           [javax.net.ssl KeyManagerFactory SSLContext SSLServerSocket SSLSocket TrustManagerFactory]))

(defn thread! [name f]
  (doto (Thread. ^Runnable f name) (.setDaemon true) (.start)))

(defn- validate-options! [options]
  (doseq [[key maximum] [[:queue-size 10000] [:max-clients 10000]
                         [:read-timeout-ms Integer/MAX_VALUE] [:connect-timeout-ms Integer/MAX_VALUE]
                         [:handshake-timeout-ms Integer/MAX_VALUE] [:registration-timeout-ms Integer/MAX_VALUE]]
          :when (contains? options key)]
    (when-not (and (integer? (get options key)) (<= 1 (get options key) maximum))
      (throw (ex-info "Invalid transport limit" {:field key})))))

(defn tls-context
  "Use PKCS12 key/trust stores. A nil trust store uses the JVM's trusted CAs."
  [{:keys [key-store key-password trust-store trust-password]}]
  (let [load-store (fn [path password]
                     (let [store (KeyStore/getInstance "PKCS12")]
                       (with-open [in (io/input-stream path)] (.load store in (.toCharArray (or password ""))))
                       store))
        km (when key-store
             (doto (KeyManagerFactory/getInstance (KeyManagerFactory/getDefaultAlgorithm))
               (.init (load-store key-store key-password) (.toCharArray (or key-password "")))))
        tm (when trust-store
             (doto (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
               (.init ^KeyStore (load-store trust-store trust-password))))]
    (doto (SSLContext/getInstance "TLS")
      (.init (when km (.getKeyManagers km)) (when tm (.getTrustManagers tm)) nil))))

(defn read-line!
  "Bounded bytes, strict UTF-8 and CRLF. Returns nil only for a clean EOF."
  [^InputStream in]
  (let [out (ByteArrayOutputStream.)]
    (loop [previous -1]
      (let [b (.read in)]
        (cond
          (= b -1) (if (zero? (.size out)) nil (throw (EOFException. "Truncated IRC line")))
          (= b 0) (message/invalid! "NUL on IRC connection")
          (= b 10) (do (when-not (= previous 13) (message/invalid! "IRC lines require CRLF"))
                       (let [bytes (.toByteArray out)
                             decoder (doto (.newDecoder StandardCharsets/UTF_8)
                                       (.onMalformedInput CodingErrorAction/REPORT)
                                       (.onUnmappableCharacter CodingErrorAction/REPORT))]
                         (str (.decode decoder (ByteBuffer/wrap bytes 0 (dec (alength bytes)))))))
          (= previous 13) (message/invalid! "Embedded CR on IRC connection")
          (>= (.size out) 4607) (message/invalid! "IRC frame exceeds maximum byte length")
          :else (do (.write out b) (recur b)))))))

(defn close-peer! [peer]
  (when (compare-and-set! (:closed? peer) false true)
    (try (.close ^Socket (:socket peer)) (catch Exception _))
    (when-let [^Thread writer @(:writer peer)] (.interrupt writer))
    (deliver (:closed peer) true))
  nil)

(defn drain-close!
  "Queue a FIFO flush/close barrier. A daemon closes stalled or full writers within timeout-ms."
  [peer timeout-ms]
  (when-not (and (integer? timeout-ms) (<= 1 timeout-ms Integer/MAX_VALUE))
    (throw (ex-info "Invalid drain timeout" {})))
  (locking (:queue peer)
    (when (and (not @(:closed? peer)) (compare-and-set! (:draining? peer) false true))
      (let [queued? (.offer ^ArrayBlockingQueue (:queue peer) ::close)]
        (thread! "irc-drain-deadline"
                 #(do (when queued? (deref (:closed peer) timeout-ms nil))
                      (close-peer! peer))))))
  nil)

(defn peer
  "A single bounded writer queue prevents slow peers from blocking routing."
  [^Socket socket {:keys [read-timeout-ms queue-size] :or {read-timeout-ms 180000 queue-size 256}}]
  (validate-options! {:read-timeout-ms read-timeout-ms :queue-size queue-size})
  (.setSoTimeout socket (int read-timeout-ms))
  (.setTcpNoDelay socket true)
  (let [peer {:socket socket :input (BufferedInputStream. (.getInputStream socket))
              :queue (ArrayBlockingQueue. (int queue-size)) :closed? (atom false)
              :draining? (atom false) :closed (promise)
              :writer (atom nil) :write-error (atom nil)}]
    (reset! (:writer peer)
            (thread! "irc-writer"
                     (fn []
                       (try
                         (let [out (.getOutputStream socket)]
                           (loop []
                             (when-not @(:closed? peer)
                               (let [item (.take ^ArrayBlockingQueue (:queue peer))]
                                 (if (= ::close item) (.flush out)
                                     (do (.write out ^bytes item) (.flush out) (recur)))))))
                         (catch InterruptedException _)
                         (catch Exception e (reset! (:write-error peer) e))
                         (finally (close-peer! peer))))))
    peer))

(defn enqueue!
  "Nonblocking enqueue only. Returns false when closed, draining or full. Never closes the socket."
  [peer msg]
  (let [bytes (.getBytes (str (message/format msg) "\r\n") StandardCharsets/UTF_8)]
    (locking (:queue peer)
      (and (not @(:closed? peer)) (not @(:draining? peer)) (.offer ^ArrayBlockingQueue (:queue peer) bytes)))))

(defn send! [peer msg]
  (let [[sent? draining?] (locking (:queue peer) [(enqueue! peer msg) @(:draining? peer)])]
    (when-not sent?
      (when-not draining? (close-peer! peer))
      (throw (ex-info "IRC peer closed, draining or write queue full" {:type ::closed}))))
  nil)

(defn read-message! [peer]
  (when-let [line (read-line! (:input peer))] (message/parse line)))

(defn connect!
  [{:keys [host port tls? ssl-context connect-timeout-ms read-timeout-ms]
    :or {host "127.0.0.1" port 6667 connect-timeout-ms 10000 read-timeout-ms 180000}
    :as config}]
  (validate-options! config)
  (when-not (<= 1 port 65535) (throw (ex-info "Invalid remote port" {})))
  (let [socket (Socket.)]
    (try
      (when-let [on-socket (:on-socket config)] (on-socket socket))
      (.connect socket (InetSocketAddress. ^String host (int port)) (int connect-timeout-ms))
      (.setSoTimeout socket (int connect-timeout-ms))
      (let [socket (if tls?
                     (let [context (or ssl-context (SSLContext/getDefault))
                           ^SSLSocket ssl (.createSocket (.getSocketFactory ^SSLContext context) socket ^String host (int port) true)
                           params (.getSSLParameters ssl)]
                       (.setEndpointIdentificationAlgorithm params "HTTPS")
                       (.setSSLParameters ssl params)
                       (.startHandshake ssl)
                       ssl)
                     socket)]
        (peer socket (assoc config :read-timeout-ms read-timeout-ms)))
      (catch Exception e (.close socket) (throw e)))))

(defn listen!
  "Bound loopback by default. handle runs per peer and must return on socket close."
  [{:keys [bind port ssl-context max-clients handshake-timeout-ms need-client-auth?]
    :or {bind "127.0.0.1" port 0 max-clients 128 handshake-timeout-ms 10000}
    :as config} handle]
  (validate-options! config)
  (when-not (<= 0 port 65535) (throw (ex-info "Invalid listen port" {})))
  (let [^ServerSocket listener (if ssl-context
                                 (.createServerSocket (.getServerSocketFactory ^SSLContext ssl-context))
                                 (ServerSocket.))
        peers (atom {}) running? (atom true) done (promise)
        server {:listener listener :peers peers :running? running? :done done :thread (atom nil)}]
    (try
      (when (and need-client-auth? (instance? SSLServerSocket listener))
        (.setNeedClientAuth ^SSLServerSocket listener true))
      (.setReuseAddress listener true)
      (.bind listener (InetSocketAddress. ^String bind (int port)))
      (catch Exception e (.close listener) (throw e)))
    (reset! (:thread server)
            (thread! "irc-listener"
                     (fn []
                       (try
                         (while @running?
                           (let [socket (.accept listener) id (str (java.util.UUID/randomUUID))]
                             (if (>= (count @peers) max-clients)
                               (.close socket)
                               (do
                                 (swap! peers assoc id {:socket socket})
                                 (thread! "irc-session"
                                          (fn []
                                            (try
                                              (when-not @running? (throw (SocketException. "Listener stopped")))
                                              (when (instance? SSLSocket socket)
                                                (.setSoTimeout socket (int handshake-timeout-ms))
                                                (.startHandshake ^SSLSocket socket))
                                              (let [peer (assoc (peer socket config) :id id :tls? (instance? SSLSocket socket))]
                                                (try
                                                  (swap! peers assoc id peer)
                                                  (when @running? (handle peer))
                                                  (catch Exception e (close-peer! peer) (throw e))
                                                  (finally
                                                    (when @(:draining? peer) @(:closed peer))
                                                    (close-peer! peer))))
                                              (catch Exception _)
                                              (finally
                                                (.close socket)
                                                (swap! peers dissoc id)))))))))
                         (catch SocketException e (when @running? (deliver done e)))
                         (catch Exception e (deliver done e))
                         (finally (deliver done :stopped))))))
    (assoc server :port (.getLocalPort listener))))

(defn stop! [server]
  (reset! (:running? server) false)
  (.close ^ServerSocket (:listener server))
  (doseq [[_ peer] @(:peers server)]
    (if (:closed? peer) (close-peer! peer) (.close ^Socket (:socket peer))))
  (deref (:done server) 5000 :timeout))

(defn wait-empty! [server timeout-ms]
  (let [end (+ (System/nanoTime) (* timeout-ms 1000000))]
    (loop []
      (if (empty? @(:peers server)) true
          (if (< (System/nanoTime) end) (do (Thread/sleep 5) (recur)) false)))))
