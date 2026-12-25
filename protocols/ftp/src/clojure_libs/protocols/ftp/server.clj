(ns clojure-libs.protocols.ftp.server
  "Embeddable Apache FtpServer. Defaults to loopback, named users, and read-only access."
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure-libs.protocols.ftp.server.auth :as auth]
            [clojure-libs.protocols.ftp.server.fs :as fs]
            [clojure.string :as str])
  (:import [java.io Closeable IOException]
           [java.net InetAddress]
           [java.util HashMap]
           [java.util.regex Pattern]
           [org.apache.ftpserver ConnectionConfigFactory DataConnectionConfigurationFactory FtpServer FtpServerFactory]
           [org.apache.ftpserver.ftplet DefaultFtpReply DefaultFtplet FileSystemFactory FtpletResult FtpRequest FtpSession UserManager]
           [org.apache.ftpserver.impl IODataConnectionFactory]
           [org.apache.ftpserver.listener Listener ListenerFactory]
           [org.apache.ftpserver.message MessageResource MessageResourceFactory]
           [org.apache.ftpserver.ssl SslConfigurationFactory]
           [org.apache.mina.core.service IoAcceptor]
           [org.apache.mina.core.session IoSession]))

(defn parse-listen [listen]
  (let [[_ ipv6 host port] (re-matches #"(?:\[([^]]+)\]|([^:]*)):([0-9]{1,5})" listen)]
    (when-not port (throw (ex-info "Listen address must be host:port or [ipv6]:port" {})))
    (let [port (Long/parseLong port)]
      (when-not (<= 0 port 65535) (throw (ex-info "Invalid listen port" {})))
      {:host (or ipv6 (not-empty host) "0.0.0.0") :port port})))

(def ^:private data-socket-fields
  ;; Apache's synchronized close cannot interrupt a pending data accept or TLS handshake.
  (mapv #(doto (.getDeclaredField IODataConnectionFactory %) (.setAccessible true))
        ["servSoc" "dataSoc"]))

(defn- interrupt-data! [connection]
  (doseq [^java.lang.reflect.Field field data-socket-fields]
    (when-let [socket (.get field connection)]
      (try (.close ^Closeable socket) (catch IOException _)))))

(defrecord Server [^FtpServer instance ^Listener listener stopped? data-connections shutdown-timeout-ms]
  Closeable
  (close [_]
    (locking stopped?
      (when (compare-and-set! stopped? false true)
        (doseq [connection (vals @data-connections)] (interrupt-data! connection))
        (doseq [^IoSession session (.getActiveSessions listener)] (.closeNow session))
        (.stop instance)))))

(defn address [server]
  {:host (.getServerAddress ^Listener (:listener server))
   :port (.getPort ^Listener (:listener server))})

(defn stop! [^Closeable server] (.close server))

(defn- shutdown-timeout! [timeout-ms]
  (when-not (and (integer? timeout-ms) (<= 0 timeout-ms Integer/MAX_VALUE))
    (throw (ex-info "Shutdown timeout must be non-negative milliseconds" {}))))

(defn shutdown!
  "Stop accepting new clients and wait for existing sessions to disconnect.
  Force-close remaining sessions at the deadline. Returns true if drained, false if expired."
  ([server] (shutdown! server (:shutdown-timeout-ms server)))
  ([server timeout-ms]
   (shutdown-timeout! timeout-ms)
   (let [{:keys [^Listener listener stopped?]} server
         deadline (+ (System/nanoTime) (* 1000000 timeout-ms))]
     (try
       (locking stopped?
         (when-not @stopped?
           ;; MINA otherwise closes existing sessions when Apache unbinds its listener.
           (doseq [^IoSession session (.getActiveSessions listener)]
             (.setCloseOnDeactivation ^IoAcceptor (.getService session) false))
           (.suspend listener)))
       (loop []
         (let [drained? (locking stopped?
                          (or @stopped? (empty? (.getActiveSessions listener))))
               remaining (- deadline (System/nanoTime))]
           (cond
             drained? true
             (<= remaining 0) false
             :else (do (Thread/sleep (long (min 20 (max 1 (quot remaining 1000000)))))
                       (recur)))))
       (finally (stop! server))))))

(defn- ssl-config [{:keys [keystore password type mode] :or {type "PKCS12" mode :explicit}}]
  (when-not (#{:explicit :implicit} mode) (throw (ex-info "Unknown server TLS mode" {})))
  (when-not (and keystore password) (throw (ex-info "TLS needs a keystore and its password" {})))
  (.createSslConfiguration
   (doto (SslConfigurationFactory.)
     (.setKeystoreFile (io/file keystore))
     (.setKeystorePassword password)
     (.setKeystoreType type)
     (.setSslProtocol (into-array String ["TLSv1.3" "TLSv1.2"])))))

(defn- active-target [command argument]
  (let [[host port]
        (if (= command "PORT")
          (let [parts (str/split (or argument "") #"," -1)]
            (when-not (and (= 6 (count parts))
                           (every? #(and (re-matches #"[0-9]{1,3}" %) (<= (Long/parseLong %) 255)) parts))
              (throw (ex-info "Malformed PORT target" {})))
            [(str/join "." (take 4 parts))
             (+ (* 256 (Long/parseLong (parts 4))) (Long/parseLong (parts 5)))])
          (let [argument (or argument "")
                delimiter (when (seq argument) (subs argument 0 1))
                parts (when delimiter (str/split argument (re-pattern (Pattern/quote delimiter)) -1))
                [start protocol host port end] parts]
            (when-not (and delimiter (<= 33 (int (first delimiter)) 126)
                           (= 5 (count parts)) (= "" start end) (re-matches #"[0-9]{1,5}" port))
              (throw (ex-info "Malformed EPRT target" {})))
            (let [port (Long/parseLong port)]
              (ftp/format-eprt protocol host port)
              [host port])))]
    (when-not (<= 1024 port 65535) (throw (ex-info "Active ports must be unprivileged" {})))
    [(InetAddress/getByName host) port]))

(defn- active-denied? [^FtpSession session ^FtpRequest request]
  (try
    (let [[host port] (active-target (.getCommand request) (.getArgument request))]
      (or (not= host (.getAddress (.getClientAddress session)))
          (= port (.getPort (.getServerAddress session)))))
    (catch Exception _ true)))

(defn- policy [tls? active? stopped? data-connections]
  (proxy [DefaultFtplet] []
    (onConnect [^FtpSession session]
      (if @stopped?
        FtpletResult/DISCONNECT
        (do (swap! data-connections assoc (.getSessionId session) (.getDataConnection session))
            FtpletResult/DEFAULT)))
    (onDisconnect [^FtpSession session]
      (swap! data-connections dissoc (.getSessionId session))
      FtpletResult/DEFAULT)
    (beforeCommand [^FtpSession session ^FtpRequest request]
      (let [command (.getCommand request)
            denied (cond
                     (= command "CCC") [534 "Clearing TLS is disabled"]
                     (and tls? (#{"USER" "PASS" "ACCT"} command) (not (.isSecure session)))
                     [534 "TLS is required before login"]
                     (and tls? (#{"RETR" "STOR" "STOU" "APPE" "LIST" "NLST" "MLSD"} command)
                          (not (.isSecure (.getDataConnection session))))
                     [536 "Protected data connections are required"]
                     (and (#{"PORT" "EPRT"} command)
                          (or (not active?) (active-denied? session request)))
                     [501 "Active target must match the client IP and use an unprivileged data port"])]
        (cond
          @stopped? FtpletResult/DISCONNECT
          denied (do (.write session (DefaultFtpReply. (int (first denied)) ^String (second denied)))
                     FtpletResult/SKIP)
          :else FtpletResult/DEFAULT)))))

(defn- messages [banner welcome]
  (let [base (.createMessageResource (MessageResourceFactory.))]
    (reify MessageResource
      (getMessage [_ code sub-id language]
        (or (when (= code 220) banner)
            (when (= code 230) welcome)
            (.getMessage base code sub-id language)))
      (getAvailableLanguages [_] (.getAvailableLanguages base))
      (getMessages [_ language] (.getMessages base language)))))

(defn start!
  "Start an FTP/FTPS server. :port 0 binds an ephemeral port. Close to stop sessions.
  Required: :root and :users [{:name :password :home :write?}] or an Apache :user-manager.
  An Apache :file-system-factory can replace the default rooted filesystem.
  :active? enables IP-checked, unprivileged active transfers. Defaults to false.
  :tls {:mode :explicit/:implicit :keystore :password :type} requires TLS for login and data."
  [options]
  (let [{:keys [host port root users user-manager file-system-factory tls passive-port-start passive-port-end
                max-connections idle-timeout-seconds name banner welcome-message active? shutdown-timeout-ms]
         :or {host "127.0.0.1" port 2121 max-connections 100 idle-timeout-seconds 300
              name "clojure-ftp" active? false shutdown-timeout-ms 30000}}
        (merge (when-let [listen (:listen options)] (parse-listen listen)) options)
        _ (when (and (contains? options :user-manager) (not (instance? UserManager user-manager)))
            (throw (ex-info "user-manager must implement Apache UserManager" {})))
        _ (when (and (contains? options :file-system-factory) (not (instance? FileSystemFactory file-system-factory)))
            (throw (ex-info "file-system-factory must implement Apache FileSystemFactory" {})))
        _ (when (and user-manager (contains? options :users))
            (throw (ex-info "Choose users or user-manager, not both" {})))
        _ (when-not (boolean? active?) (throw (ex-info "active? must be a boolean" {})))
        _ (shutdown-timeout! shutdown-timeout-ms)
        _ (ftp/clean-text host)
        _ (when-not (and (integer? port) (<= 0 port 65535)) (throw (ex-info "Invalid listen port" {})))
        _ (doseq [value [max-connections idle-timeout-seconds]]
            (when-not (and (integer? value) (<= 1 value Integer/MAX_VALUE))
              (throw (ex-info "Connection and timeout limits must be positive integers" {}))))
        root (fs/root-path root)
        users (or user-manager (auth/static-users (.toFile root) users))
        banner (ftp/clean-text (or banner (str "Welcome to " (ftp/clean-text name))))
        _ (when welcome-message (ftp/clean-text welcome-message))
        ssl (when tls (ssl-config tls))
        data (doto (DataConnectionConfigurationFactory.)
               (.setActiveEnabled active?)
               (.setActiveIpCheck true)
               (.setPassiveIpCheck true)
               (.setPassiveAddress host)
               (.setIdleTime (int idle-timeout-seconds)))
        listener (doto (ListenerFactory.)
                   (.setServerAddress host)
                   (.setPort (int port))
                   (.setIdleTimeout (int idle-timeout-seconds)))
        factory (FtpServerFactory.)
        stopped? (atom false)
        data-connections (atom {})]
    (when (or passive-port-start passive-port-end)
      (when-not (and (integer? passive-port-start) (integer? passive-port-end)
                     (<= 1 passive-port-start passive-port-end 65535))
        (throw (ex-info "Invalid passive port range" {})))
      (.setPassivePorts data (str passive-port-start "-" passive-port-end)))
    (when ssl
      (.setSslConfiguration listener ssl)
      (.setImplicitSsl listener (= :implicit (:mode tls)))
      (.setSslConfiguration data ssl))
    (.setDataConnectionConfiguration listener (.createDataConnectionConfiguration data))
    (let [listener (.createListener listener)]
      (.addListener factory "default" listener)
      (.setUserManager factory users)
      (.setFileSystem factory (or file-system-factory (fs/factory (.toFile root))))
      (.setMessageResource factory (messages banner welcome-message))
      (.setFtplets factory (HashMap. {"policy" (policy (boolean tls) active? stopped? data-connections)}))
      (.setConnectionConfig factory
                            (.createConnectionConfig
                             (doto (ConnectionConfigFactory.)
                               (.setAnonymousLoginEnabled false)
                               (.setMaxLogins (int max-connections))
                               (.setMaxThreads (int (max 2 (min 16 max-connections))))
                               (.setLoginFailureDelay 100))))
      (let [instance (.createServer factory)]
        (try (.start instance)
             (->Server instance listener stopped? data-connections shutdown-timeout-ms)
             (catch Throwable error (.stop instance) (throw error)))))))
