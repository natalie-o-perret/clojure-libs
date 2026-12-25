(ns clojure-libs.protocols.sftp.daemon
  "Apache MINA SSHD adapter. The existing subsystem owns all SFTP operations."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.server :as subsystem])
  (:import [java.io Closeable IOException InputStream OutputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption Path]
           [java.nio.file.attribute PosixFilePermission]
           [java.security KeyPair MessageDigest]
           [org.apache.sshd.common NamedResource]
           [org.apache.sshd.common.channel ChannelListener]
           [org.apache.sshd.common.config.keys KeyUtils]
           [org.apache.sshd.common.keyprovider FileKeyPairProvider KeyPairProvider]
           [org.apache.sshd.server ExitCallback SshServer]
           [org.apache.sshd.server.auth.password PasswordAuthenticator UserAuthPasswordFactory]
           [org.apache.sshd.server.channel ChannelSession ChannelSessionFactory]
           [org.apache.sshd.server.command Command]
           [org.apache.sshd.server.forward RejectAllForwardingFilter]
           [org.apache.sshd.server.keyprovider AbstractGeneratorHostKeyProvider]
           [org.apache.sshd.server.subsystem SubsystemFactory]))

(defn- invalid! [^String message] (throw (IllegalArgumentException. message)))
(def ^:private nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- private-file ^Path [file]
  (let [^Path path (if (instance? Path file) file (.toPath (io/file file)))]
    (when-not (and (Files/isRegularFile path nofollow) (Files/isReadable path))
      (invalid! "A readable existing regular private file is required"))
    (let [permissions (set (Files/getPosixFilePermissions path nofollow))]
      (when (or (not (contains? permissions PosixFilePermission/OWNER_READ))
                (seq (disj permissions PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE)))
        (invalid! "Private files must have owner-only permissions (0600 or 0400)")))
    path))

(defn read-secret
  "Read an owner-only password file, removing one optional final newline."
  [file]
  (let [path (private-file file)]
    (when (> (Files/size path) 4096) (invalid! "Password file is too large"))
    (str/replace (Files/readString path StandardCharsets/UTF_8) #"\r?\n$" "")))

(defn- checked-provider ^KeyPairProvider [^KeyPairProvider provider]
  (when (instance? AbstractGeneratorHostKeyProvider provider)
    (invalid! "Generating host key providers are not allowed"))
  (let [keys (vec (.loadKeys provider nil))]
    (when (empty? keys) (invalid! "Host key provider returned no private keys"))
    (doseq [^KeyPair pair keys]
      (when-not (and pair (.getPrivate pair) (.getPublic pair)
                     (contains? #{"ssh-rsa" "ssh-ed25519" "ecdsa-sha2-nistp256"
                                  "ecdsa-sha2-nistp384" "ecdsa-sha2-nistp521"}
                                (KeyUtils/getKeyType pair))
                     (if (= "ssh-rsa" (KeyUtils/getKeyType pair))
                       (>= (KeyUtils/getKeySize (.getPublic pair)) 2048) true))
        (invalid! "Unsupported, incomplete or undersized host key")))
    (KeyPairProvider/wrap ^Iterable keys)))

(defn host-key-provider
  "Load existing key material without generating or writing any host keys."
  ^KeyPairProvider [file]
  (checked-provider (FileKeyPairProvider. (private-file file))))

(defn- named-user? [username]
  (and (string? username) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9_.@-]{0,127}" username))
       (not (contains? #{"anonymous" "demo"} (str/lower-case username)))))

(defn- password? [password]
  (and (string? password) (<= 16 (count password) 1024)))

(defn password-authenticator
  "Authenticate only named users. Callback exceptions reject authentication."
  ^PasswordAuthenticator [usernames authenticate]
  (when-not (and (set? usernames) (seq usernames) (every? named-user? usernames) (fn? authenticate))
    (invalid! "Explicit named users and an authentication callback are required"))
  (reify PasswordAuthenticator
    (authenticate [_ username password session]
      (boolean (and (contains? usernames username) (password? password)
                    (try (true? (authenticate username password session))
                         (catch Exception _ false)))))))

(defn credentials-authenticator
  "Build password authentication from an explicit username/password map."
  ^PasswordAuthenticator [users]
  (when-not (and (map? users) (seq users) (every? named-user? (keys users))
                 (every? password? (vals users)))
    (invalid! "Named users with passwords of 16..1024 characters are required"))
  (let [secrets (into {} (map (fn [[username ^String password]]
                                [username (.getBytes password StandardCharsets/UTF_8)]) users))]
    (password-authenticator
     (set (keys users))
     (fn [username ^String password _]
       (MessageDigest/isEqual ^bytes (get secrets username)
                              (.getBytes password StandardCharsets/UTF_8))))))

(defn- close-streams! [state]
  (doseq [stream (distinct (map @state [:in :out :err]))]
    (when (instance? Closeable stream)
      (try (.close ^Closeable stream) (catch Exception _)))))

(defn- finish-command! [commands state command code]
  (let [[before _] (swap-vals! state assoc :finished? true)]
    (when-not (:finished? before)
      (try
        (close-streams! state)
        (when-let [^ChannelSession channel (:channel before)]
          (.removeChannelListener channel (:listener before)))
        (when-let [^ExitCallback callback (:callback before)]
          (.onExit callback (int code) (if (zero? code) "" "SFTP subsystem failed") false))
        (finally (swap! commands disj command))))))

(defn- set-command-value! [state key value]
  (locking state
    (when (or (:started? @state) (:destroyed? @state) (:finished? @state))
      (when (instance? Closeable value) (.close ^Closeable value))
      (throw (IllegalStateException. "SFTP command is no longer configurable")))
    (swap! state assoc key value)))

(defn- destroy-command! [commands state command]
  (let [thread (locking state
                 (swap! state assoc :destroyed? true)
                 (:thread @state))]
    (when (and thread (not (identical? thread (Thread/currentThread))))
      (.interrupt ^Thread thread))
    (close-streams! state)
    (if thread
      (when-not (identical? thread (Thread/currentThread))
        (.join ^Thread thread 5000)
        (when (.isAlive ^Thread thread) (throw (IOException. "SFTP subsystem did not stop"))))
      (finish-command! commands state command 0))))

(defrecord Subsystem [fs commands state]
  Command
  (setInputStream [_ stream] (set-command-value! state :in stream))
  (setOutputStream [_ stream] (set-command-value! state :out stream))
  (setErrorStream [_ stream] (set-command-value! state :err stream))
  (setExitCallback [_ callback] (set-command-value! state :callback callback))
  (start [this _ _]
    (locking state
      (when (or (:started? @state) (:destroyed? @state) (:finished? @state))
        (throw (IllegalStateException. "SFTP command cannot be started again")))
      (when-not (and (instance? InputStream (:in @state))
                     (instance? OutputStream (:out @state)) (:callback @state))
        (throw (IllegalStateException. "SFTP command needs streams and an exit callback")))
      (let [thread (Thread.
                    (fn []
                      (let [code (try
                                   (subsystem/serve! fs (:in @state) (:out @state))
                                   0
                                   (catch Exception _ (if (:destroyed? @state) 0 1)))]
                        (finish-command! commands state this code)))
                    "sftp-subsystem")]
        (.setDaemon thread true)
        (swap! state assoc :started? true :thread thread)
        (.start thread))))
  (destroy [this _] (destroy-command! commands state this)))

(defrecord SubsystemFactoryAdapter [fs commands closed]
  SubsystemFactory
  (getName [_] "sftp")
  (createSubsystem [_ channel]
    (locking commands
      (when @closed (throw (IOException. "SFTP subsystem factory is closed")))
      (let [state (atom {})
            command (->Subsystem fs commands state)
            listener (reify ChannelListener
                       (channelClosed [_ _ _] (.destroy ^Command command channel)))]
        (swap! state assoc :channel channel :listener listener)
        (swap! commands conj command)
        (when channel (.addChannelListener ^ChannelSession channel listener))
        command)))
  Closeable
  (close [_]
    (let [active (locking commands
                   (reset! closed true)
                   @commands)
          failure (atom nil)]
      (doseq [^Command command active]
        (try (.destroy command nil)
             (catch Exception error
               (if-let [^Throwable first-error @failure]
                 (.addSuppressed first-error error)
                 (reset! failure error)))))
      (when-let [error @failure] (throw error)))))

(defn subsystem-factory
  "Create a Closeable MINA subsystem factory sharing one supplied backend."
  ^SubsystemFactoryAdapter [fs]
  (->SubsystemFactoryAdapter fs (atom #{}) (atom false)))

(defrecord Daemon [^SshServer server ^Closeable fs ^Closeable factory closed]
  Closeable
  (close [_]
    (when (compare-and-set! closed false true)
      (try (.close factory)
           (finally
             (try (.stop server true)
                  (finally (.close fs))))))))

(defn create-daemon
  "Configure an unstarted SSH server. Closing it also closes its owned backend."
  [{:keys [root host port host-key key-provider users usernames authenticate]
    :or {host "127.0.0.1" port 2022} :as config}]
  (when (or (seq (apply dissoc config [:root :host :port :host-key :key-provider
                                       :users :usernames :authenticate]))
            (nil? root) (not (and (string? host) (not (str/blank? host))))
            (not (and (integer? port) (<= 0 port 65535)))
            (= (some? host-key) (some? key-provider))
            (and key-provider (not (instance? KeyPairProvider key-provider)))
            (if users (or usernames authenticate) (not (and usernames authenticate))))
    (invalid! "Expected root, host key and exactly one explicit authentication configuration"))
  (let [auth (if users (credentials-authenticator users)
                 (password-authenticator usernames authenticate))
        provider (if host-key (host-key-provider host-key) (checked-provider key-provider))
        fs (backend/filesystem root)
        factory (subsystem-factory fs)
        server (SshServer/setUpDefaultServer)]
    (try
      (.setHost server host)
      (.setPort server (int port))
      (.setKeyPairProvider server provider)
      (.setPasswordAuthenticator server auth)
      (.setUserAuthFactories server [UserAuthPasswordFactory/INSTANCE])
      (.setChannelFactories server [ChannelSessionFactory/INSTANCE])
      (.setSubsystemFactories server [factory])
      (.setShellFactory server nil)
      (.setCommandFactory server nil)
      (.setAgentFactory server nil)
      (.setGlobalRequestHandlers server [])
      (.setForwardingFilter server RejectAllForwardingFilter/INSTANCE)
      (.setSignatureFactories server (vec (remove #(contains? #{"ssh-rsa" "ssh-dss"
                                                                "ssh-rsa-cert-v01@openssh.com"}
                                                              (.getName ^NamedResource %))
                                                  (.getSignatureFactories server))))
      (.setMacFactories server (vec (remove #(str/includes? (.getName ^NamedResource %) "sha1")
                                            (.getMacFactories server))))
      (->Daemon server fs factory (atom false))
      (catch Throwable error
        (try (.close factory) (finally (.close ^Closeable fs)))
        (.close server true)
        (throw error)))))

(defn start!
  "Configure and start the listener. Close the returned Daemon to stop it."
  [config]
  (let [daemon (create-daemon config)]
    (try (.start ^SshServer (:server daemon))
         daemon
         (catch Throwable error
           (try (.close ^Closeable daemon) (catch Throwable _))
           (throw error)))))
