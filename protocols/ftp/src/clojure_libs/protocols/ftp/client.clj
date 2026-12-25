(ns clojure-libs.protocols.ftp.client
  "Blocking Commons Net client. Use one client per thread. Streams remain caller-owned."
  (:require [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure.string :as str])
  (:import [java.io InputStream OutputStream]
           [java.time Duration]
           [javax.net.ssl SNIHostName SSLContext SSLSocket]
           [org.apache.commons.net.ftp FTP FTPClient FTPFile FTPSClient]))

(defn reply [^FTPClient client]
  {:code (.getReplyCode client) :text (.getReplyString client)
   :lines (vec (.getReplyStrings client))})

(defn- checked [^FTPClient client result]
  (when-not result (throw (ex-info "FTP operation rejected" {:reply (reply client)})))
  result)

(defn close! [^FTPClient client]
  (when (.isConnected client)
    (try (.logout client) (finally (.disconnect client)))))

(defn login!
  ([client user password] (login! client user password nil))
  ([^FTPClient client user password account]
   (ftp/clean-text user)
   (ftp/clean-text password)
   (when account (ftp/clean-text account))
   (checked client (if account (.login client user password account)
                       (.login client user password)))
   (checked client (.setFileType client FTP/BINARY_FILE_TYPE))
   client))

(defn connect
  "Connect and optionally log in. :tls is nil, :explicit or :implicit.
  FTPS uses JVM trust, hostname verification, TLS 1.2+, and PROT P.
  Supply a trusted :ssl-context for a private CA. No insecure TLS switch is provided."
  [{:keys [host port user password account tls ssl-context connect-timeout-ms
           read-timeout-ms data-timeout-ms disable-epsv?]
    :or {host "localhost" connect-timeout-ms 30000 read-timeout-ms 120000
         data-timeout-ms 120000}}]
  (ftp/clean-text host)
  (when (str/blank? host) (throw (ex-info "FTP host is required" {})))
  (doseq [timeout [connect-timeout-ms read-timeout-ms data-timeout-ms]]
    (when-not (and (integer? timeout) (<= 1 timeout Integer/MAX_VALUE))
      (throw (ex-info "FTP timeouts must be positive milliseconds" {}))))
  (when-not (contains? #{nil :explicit :implicit} tls) (throw (ex-info "Unknown TLS mode" {})))
  (when (and ssl-context (nil? tls)) (throw (ex-info "SSL context requires a TLS mode" {})))
  (let [port (or port (if (= tls :implicit) 990 21))
        _ (when-not (and (integer? port) (<= 1 port 65535))
            (throw (ex-info "Invalid FTP port" {})))
        client (if tls
                 (doto (proxy [FTPSClient] [(= tls :implicit) (or ssl-context (SSLContext/getDefault))]
                         (_prepareDataSocket_ [socket]
                           (when (instance? SSLSocket socket)
                             (let [socket ^SSLSocket socket
                                   parameters (.getSSLParameters socket)]
                               (.setEndpointIdentificationAlgorithm parameters "HTTPS")
                               (when-not (or (str/includes? host ":") (re-matches #"[0-9.]+" host))
                                 (.setServerNames parameters [(SNIHostName. host)]))
                               (.setSSLParameters socket parameters)))))
                   (.setEndpointCheckingEnabled true)
                   (.setEnabledProtocols (into-array String ["TLSv1.3" "TLSv1.2"])))
                 (FTPClient.))]
    (.setConnectTimeout client (int connect-timeout-ms))
    (.setDefaultTimeout client (int read-timeout-ms))
    (.setDataTimeout client (Duration/ofMillis data-timeout-ms))
    (.setControlEncoding client "UTF-8")
    (.setUseEPSVwithIPv4 client (not disable-epsv?))
    (.setRemoteVerificationEnabled client true)
    (try
      (.connect client ^String host (int port))
      (checked client (= (if (= tls :explicit) 234 220) (.getReplyCode client)))
      (when tls
        (.execPBSZ ^FTPSClient client 0)
        (.execPROT ^FTPSClient client "P"))
      (when user (login! client user (or password "") account))
      (.enterLocalPassiveMode client)
      client
      (catch Throwable error
        (when (.isConnected client)
          (try (.disconnect client) (catch Exception _)))
        (throw error)))))

(defmacro with-client [[binding options] & body]
  `(let [~binding (connect ~options)]
     (try ~@body (finally (close! ~binding)))))

(defn command!
  "Send a validated raw command. Commons Net can throw TLS exceptions for rejected TLS commands."
  ([client name] (command! client name ""))
  ([^FTPClient client name arg]
   (let [{:keys [name arg]} (ftp/parse-command (ftp/format-command name arg))]
     (.sendCommand client name arg)
     (reply client))))

(defn pwd [^FTPClient client] (or (.printWorkingDirectory client) (checked client false)))
(defn cwd! [^FTPClient client path] (checked client (.changeWorkingDirectory client (ftp/clean-text path))))
(defn cdup! [client] (cwd! client ".."))
(defn mkdir! [^FTPClient client path] (checked client (.makeDirectory client (ftp/clean-text path))))
(defn rmdir! [^FTPClient client path] (checked client (.removeDirectory client (ftp/clean-text path))))
(defn delete! [^FTPClient client path] (checked client (.deleteFile client (ftp/clean-text path))))
(defn rename! [^FTPClient client from to]
  (ftp/clean-text from)
  (ftp/clean-text to)
  (checked client (.rename client from to)))

(defn upload!
  "Upload input to path. Does not close input. :append? uses APPE."
  ([client path input] (upload! client path input {}))
  ([^FTPClient client path ^InputStream input {:keys [append?]}]
   (ftp/clean-text path)
   (checked client (if append? (.appendFile client path input) (.storeFile client path input)))))

(defn download!
  "Download path to output. Does not close output. :offset supports restart."
  ([client path output] (download! client path output {}))
  ([^FTPClient client path ^OutputStream output {:keys [offset] :or {offset 0}}]
   (ftp/clean-text path)
   (when-not (and (integer? offset) (<= 0 offset Long/MAX_VALUE))
     (throw (ex-info "Invalid restart offset" {})))
   (.setRestartOffset client (long offset))
   (try (checked client (.retrieveFile client path output))
        (finally (.setRestartOffset client 0)))))

(defn- entry [^FTPFile file]
  {:name (.getName file) :size (.getSize file) :directory? (.isDirectory file)
   :modified (some-> (.getTimestamp file) .toInstant)
   :owner (.getUser file) :group (.getGroup file)})

(defn list-files
  ([client] (list-files client ""))
  ([^FTPClient client path]
   (let [files (.listFiles client (ftp/clean-text path))]
     (checked client (<= 200 (.getReplyCode client) 299))
     (mapv entry files))))

(defn mlsd
  ([client] (mlsd client ""))
  ([^FTPClient client path]
   (let [files (.mlistDir client (ftp/clean-text path))]
     (checked client (<= 200 (.getReplyCode client) 299))
     (mapv entry files))))

(defn features [^FTPClient client]
  (checked client (.features client))
  (:lines (reply client)))
(defn supports? [^FTPClient client feature] (.hasFeature client (ftp/clean-text feature)))
(defn noop! [^FTPClient client] (checked client (.sendNoOp client)))
(defn size [^FTPClient client path]
  (let [result (command! client "SIZE" (ftp/clean-text path))]
    (checked client (= 213 (:code result)))
    (Long/parseLong (str/trim (subs (:text result) 4)))))
(defn mdtm [^FTPClient client path]
  (or (.getModificationTime client (ftp/clean-text path)) (checked client false)))
