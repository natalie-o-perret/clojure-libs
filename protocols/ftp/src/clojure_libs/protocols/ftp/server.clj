(ns clojure-libs.protocols.ftp.server
  "Embeddable Apache FtpServer. Defaults to loopback, named users, and read-only access."
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure-libs.protocols.ftp.server.auth :as auth]
            [clojure-libs.protocols.ftp.server.fs :as fs])
  (:import [java.io Closeable]
           [java.util HashMap]
           [org.apache.ftpserver ConnectionConfigFactory DataConnectionConfigurationFactory FtpServer FtpServerFactory]
           [org.apache.ftpserver.ftplet DefaultFtpReply DefaultFtplet FtpletResult FtpRequest FtpSession]
           [org.apache.ftpserver.listener Listener ListenerFactory]
           [org.apache.ftpserver.message MessageResource MessageResourceFactory]
           [org.apache.ftpserver.ssl SslConfigurationFactory]))

(defn parse-listen [listen]
  (let [[_ ipv6 host port] (re-matches #"(?:\[([^]]+)\]|([^:]*)):([0-9]{1,5})" listen)]
    (when-not port (throw (ex-info "Listen address must be host:port or [ipv6]:port" {})))
    (let [port (Long/parseLong port)]
      (when-not (<= 0 port 65535) (throw (ex-info "Invalid listen port" {})))
      {:host (or ipv6 (not-empty host) "0.0.0.0") :port port})))

(defrecord Server [^FtpServer instance ^Listener listener stopped?]
  Closeable
  (close [_] (when (compare-and-set! stopped? false true) (.stop instance))))

(defn address [server]
  {:host (.getServerAddress ^Listener (:listener server))
   :port (.getPort ^Listener (:listener server))})

(defn stop! [^Closeable server] (.close server))

(defn- ssl-config [{:keys [keystore password type mode] :or {type "PKCS12" mode :explicit}}]
  (when-not (#{:explicit :implicit} mode) (throw (ex-info "Unknown server TLS mode" {})))
  (when-not (and keystore password) (throw (ex-info "TLS needs a keystore and its password" {})))
  (.createSslConfiguration
   (doto (SslConfigurationFactory.)
     (.setKeystoreFile (io/file keystore))
     (.setKeystorePassword password)
     (.setKeystoreType type)
     (.setSslProtocol (into-array String ["TLSv1.3" "TLSv1.2"])))))

(defn- policy [tls?]
  (proxy [DefaultFtplet] []
    (beforeCommand [^FtpSession session ^FtpRequest request]
      (let [command (.getCommand request)
            denied (cond
                     (= command "CCC") [534 "Clearing TLS is disabled"]
                     (and tls? (#{"USER" "PASS" "ACCT"} command) (not (.isSecure session)))
                     [534 "TLS is required before login"]
                     (and tls? (#{"RETR" "STOR" "STOU" "APPE" "LIST" "NLST" "MLSD"} command)
                          (not (.isSecure (.getDataConnection session))))
                     [536 "Protected data connections are required"])]
        (if denied
          (do (.write session (DefaultFtpReply. (int (first denied)) ^String (second denied)))
              FtpletResult/SKIP)
          FtpletResult/DEFAULT)))))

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
  Required: :root and :users [{:name :password :home :write?}].
  :tls {:mode :explicit/:implicit :keystore :password :type} requires TLS for login and data."
  [options]
  (let [{:keys [host port root users tls passive-port-start passive-port-end
                max-connections idle-timeout-seconds name banner welcome-message]
         :or {host "127.0.0.1" port 2121 max-connections 100 idle-timeout-seconds 300
              name "clojure-ftp"}}
        (merge (when-let [listen (:listen options)] (parse-listen listen)) options)
        _ (ftp/clean-text host)
        _ (when-not (and (integer? port) (<= 0 port 65535)) (throw (ex-info "Invalid listen port" {})))
        _ (doseq [value [max-connections idle-timeout-seconds]]
            (when-not (and (integer? value) (<= 1 value Integer/MAX_VALUE))
              (throw (ex-info "Connection and timeout limits must be positive integers" {}))))
        root (fs/root-path root)
        users (auth/static-users (.toFile root) users)
        banner (ftp/clean-text (or banner (str "Welcome to " (ftp/clean-text name))))
        _ (when welcome-message (ftp/clean-text welcome-message))
        ssl (when tls (ssl-config tls))
        data (doto (DataConnectionConfigurationFactory.)
               (.setActiveEnabled false)
               (.setActiveIpCheck true)
               (.setPassiveIpCheck true)
               (.setPassiveAddress host)
               (.setIdleTime (int idle-timeout-seconds)))
        listener (doto (ListenerFactory.)
                   (.setServerAddress host)
                   (.setPort (int port))
                   (.setIdleTimeout (int idle-timeout-seconds)))
        factory (FtpServerFactory.)]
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
      (.setFileSystem factory (fs/factory))
      (.setMessageResource factory (messages banner welcome-message))
      (.setFtplets factory (HashMap. {"policy" (policy (boolean tls))}))
      (.setConnectionConfig factory
                            (.createConnectionConfig
                             (doto (ConnectionConfigFactory.)
                               (.setAnonymousLoginEnabled false)
                               (.setMaxLogins (int max-connections))
                               (.setMaxThreads (int (max 2 (min 16 max-connections))))
                               (.setLoginFailureDelay 100))))
      (let [instance (.createServer factory)]
        (try (.start instance)
             (->Server instance listener (atom false))
             (catch Throwable error (.stop instance) (throw error)))))))
