(ns clojure-libs.protocols.sftp.daemon-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.daemon :as daemon]
            [clojure-libs.protocols.sftp.daemon-main :as cli]
            [clojure-libs.protocols.sftp.test-support :as support]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable IOException]
           [java.nio.file Files LinkOption OpenOption Path]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.security KeyPair KeyPairGenerator]
           [java.util.concurrent CountDownLatch TimeUnit]
           [org.apache.sshd.common.config.keys KeyUtils]
           [org.apache.sshd.common.config.keys.writer.openssh OpenSSHKeyPairResourceWriter]
           [org.apache.sshd.common.keyprovider KeyPairProvider]
           [org.apache.sshd.server ExitCallback SshServer]
           [org.apache.sshd.server.auth.password PasswordAuthenticator]
           [org.apache.sshd.server.channel ChannelSession]
           [org.apache.sshd.server.command Command]
           [org.apache.sshd.server.forward StaticDecisionForwardingFilter]
           [org.apache.sshd.server.keyprovider SimpleGeneratorHostKeyProvider]
           [org.apache.sshd.server.subsystem SubsystemFactory]))

(def ^:private password "test-only-credential-2026-unique")
(def ^:private pair
  (delay (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))))
(def ^:private nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- provider [] (KeyPairProvider/wrap (into-array KeyPair [@pair])))
(defn- config [root] {:root root :key-provider (provider) :users {"alice" password} :port 0})

(defn- private-file [^Path path contents]
  (Files/createFile path (into-array FileAttribute
                                     [(PosixFilePermissions/asFileAttribute
                                       (PosixFilePermissions/fromString "rw-------"))]))
  (Files/write path (.getBytes ^String contents java.nio.charset.StandardCharsets/UTF_8)
               (make-array OpenOption 0))
  path)

(defn- key-file [^Path path ^KeyPair pair]
  (private-file path "")
  (with-open [out (Files/newOutputStream path (make-array OpenOption 0))]
    (.writePrivateKey OpenSSHKeyPairResourceWriter/INSTANCE pair "test-only" nil out))
  path)

(defn- command [^SubsystemFactory factory channel]
  (let [[left right] (support/pipe-pair)
        command (.createSubsystem factory channel)
        exit (promise) calls (atom 0)]
    (.setInputStream command (:in left))
    (.setOutputStream command (:out left))
    (.setErrorStream command (ByteArrayOutputStream.))
    (.setExitCallback command (reify ExitCallback
                                (onExit [_ code message immediate?]
                                  (swap! calls inc)
                                  (deliver exit {:code code :message message :immediate? immediate?}))))
    (.start command channel nil)
    {:command command :exit exit :calls calls
     :client (client/connect (:in right) (:out right))}))

(defn- stopped? [connection]
  (let [^Thread thread (:thread @(:state (:command connection)))]
    (.join thread 5000)
    (not (.isAlive thread))))

(deftest explicit-named-password-authentication
  (let [auth (daemon/credentials-authenticator {"alice" password})]
    (is (.authenticate auth "alice" password nil))
    (doseq [[username secret] [["alice" "incorrect-but-long-credential"]
                               ["unknown" password] ["anonymous" password] ["demo" password]
                               ["" password] ["alice" "demo"] ["alice" ""] ["alice" nil]]]
      (is (false? (.authenticate auth username secret nil)))))
  (doseq [users [{} {"anonymous" password} {"demo" password} {"" password}
                 {"alice" "demo"} {"alice" ""} {"alice" nil}]]
    (is (thrown? IllegalArgumentException (daemon/credentials-authenticator users))))
  (let [seen (atom [])
        auth (daemon/password-authenticator #{"alice"}
                                            (fn [username secret session]
                                              (swap! seen conj [username secret session]) true))]
    (is (false? (.authenticate auth "unknown" password nil)))
    (is (false? (.authenticate auth "alice" "demo" nil)))
    (is (empty? @seen))
    (is (.authenticate auth "alice" password nil))
    (is (= [["alice" password nil]] @seen)))
  (is (false? (.authenticate (daemon/password-authenticator #{"alice"}
                                                            (fn [& _] (throw (IOException. "Unavailable"))))
                             "alice" password nil))))

(deftest existing-host-keys-are-validated-and-never-written
  (support/with-directory [directory]
    (let [path (key-file (.resolve directory "host-key") @pair)
          before (vec (Files/readAllBytes path))
          loaded (vec (.loadKeys (daemon/host-key-provider path) nil))]
      (is (= 1 (count loaded)))
      (is (KeyUtils/compareKeyPairs @pair (first loaded)))
      (is (= before (vec (Files/readAllBytes path))))
      (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "rw-r--r--"))
      (is (thrown? IllegalArgumentException (daemon/host-key-provider path)))
      (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "r--------"))
      (is (KeyUtils/compareKeyPairs @pair (first (.loadKeys (daemon/host-key-provider path) nil))))
      (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "rw-------"))
      (let [link (.resolve directory "link")]
        (Files/createSymbolicLink link path (make-array FileAttribute 0))
        (is (thrown? IllegalArgumentException (daemon/host-key-provider link)))))
    (let [missing (.resolve directory "missing")
          invalid (private-file (.resolve directory "invalid") "not a private key")]
      (is (thrown? IllegalArgumentException (daemon/host-key-provider missing)))
      (is (not (Files/exists missing nofollow)))
      (is (thrown? IllegalArgumentException (daemon/host-key-provider invalid)))
      (is (= "not a private key" (Files/readString invalid))))
    (let [ed25519 (KeyUtils/generateKeyPair "ssh-ed25519" 256)
          path (key-file (.resolve directory "ed25519") ed25519)]
      (is (KeyUtils/compareKeyPairs ed25519 (first (.loadKeys (daemon/host-key-provider path) nil)))))))

(deftest configured-server-exposes-only-authenticated-sftp
  (support/with-directory [root]
    (with-open [service (daemon/create-daemon (config root))]
      (let [^SshServer server (:server service)
            factory (first (.getSubsystemFactories server))
            ^Command first-command (.createSubsystem ^SubsystemFactory factory nil)
            ^Command second-command (.createSubsystem ^SubsystemFactory factory nil)
            filter ^StaticDecisionForwardingFilter (.getForwardingFilter server)]
        (is (not (.isStarted server)))
        (is (= ["sftp"] (mapv #(.getName %) (.getSubsystemFactories server))))
        (is (= ["session"] (mapv #(.getName %) (.getChannelFactories server))))
        (is (= ["password"] (mapv #(.getName %) (.getUserAuthFactories server))))
        (is (nil? (.getShellFactory server)))
        (is (nil? (.getCommandFactory server)))
        (is (nil? (.getAgentFactory server)))
        (is (empty? (.getGlobalRequestHandlers server)))
        (is (false? (.isAccepted filter)))
        (is (not-any? #{"ssh-rsa" "ssh-dss" "ssh-rsa-cert-v01@openssh.com"}
                      (map #(.getName %) (.getSignatureFactories server))))
        (is (not-any? #(re-find #"sha1" (.getName %)) (.getMacFactories server)))
        (is (.authenticate (.getPasswordAuthenticator server) "alice" password nil))
        (is (identical? (:fs first-command) (:fs second-command)))
        (is (identical? (:fs first-command) (:fs service)))
        (.destroy first-command nil)
        (.destroy first-command nil)
        (.destroy second-command nil)
        (is (empty? @(:commands (:factory service))))))
    (doseq [bad [(dissoc (config root) :users)
                 (assoc (config root) :users {"alice" "demo"})
                 (assoc (config root) :users {"anonymous" password})
                 (assoc (config root) :port -1)
                 (assoc (config root) :key-provider KeyPairProvider/EMPTY_KEYPAIR_PROVIDER)
                 (assoc (config root) :key-provider
                        (KeyPairProvider/wrap (into-array KeyPair [(KeyPair. (.getPublic @pair) nil)])))
                 (assoc (config root) :shell true)]]
      (is (thrown? IllegalArgumentException (daemon/create-daemon bad))))))

(defn- observed-backend [fs files directories]
  (reify backend/Backend
    (stat-path [_ path follow?] (backend/stat-path fs path follow?))
    (open-path [_ path flags attrs]
      (let [file (backend/open-path fs path flags attrs)] (swap! files conj (:channel file)) file))
    (open-directory [_ path]
      (let [directory (backend/open-directory fs path)] (swap! directories conj directory) directory))
    (mkdir-path! [_ path attrs] (backend/mkdir-path! fs path attrs))
    (remove-path! [_ path directory?] (backend/remove-path! fs path directory?))
    (rename-path! [_ from to] (backend/rename-path! fs from to))))

(deftest created-command-serves-binary-sftp-and-cleans-up-on-eof
  (support/with-directory [root]
    (let [files (atom []) directories (atom [])]
      (with-open [fs (backend/filesystem root)
                  factory (daemon/subsystem-factory (observed-backend fs files directories))]
        (let [{:keys [client exit calls command] :as connection} (command factory nil)
              data (byte-array (map unchecked-byte (take 70003 (cycle (range 256)))))
              output (ByteArrayOutputStream.)]
          (try
            (client/mkdir! client "/files")
            (client/upload! client "/files/binary" (ByteArrayInputStream. data))
            (client/download! client "/files/binary" output)
            (is (= (seq data) (seq (.toByteArray output))))
            (client/rename! client "/files/binary" "/files/renamed")
            (is (= 70003 (:size (client/stat client "/files/renamed"))))
            (is (= ["renamed"] (mapv :name (client/read-dir client "/files"))))
            (is (= 3 (support/remote-code #(client/create client "/../escape"))))
            (client/create client "/abandoned")
            (.close ^Closeable client)
            (is (= 0 (:code (deref exit 5000 ::timeout))))
            (is (stopped? connection))
            (.destroy ^Command command nil)
            (is (= 1 @calls))
            (is (empty? @(:commands factory)))
            (is (every? #(not (.isOpen ^java.nio.channels.Channel %)) @files))
            (is (every? #(deref (:closed %)) @directories))
            (finally (.close ^Closeable client) (.destroy ^Command command nil))))))))

(deftest destroy-disconnect-and-factory-close-stop-active-commands
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)
                factory (daemon/subsystem-factory fs)]
      (doseq [mode [:destroy :disconnect :factory-close]]
        (let [channel (ChannelSession.)
              {:keys [client exit calls command] :as connection} (command factory channel)]
          (try
            (client/create client "/abandoned")
            (case mode
              :destroy (.destroy ^Command command channel)
              :disconnect (.channelClosed (.getChannelListenerProxy channel) channel nil)
              :factory-close (.close ^Closeable factory))
            (is (= 0 (:code (deref exit 5000 ::timeout))))
            (is (stopped? connection))
            (is (= 1 @calls))
            (is (empty? @(:commands factory)))
            (is (thrown? IOException (client/stat client "/")))
            (is (thrown? IllegalStateException (.start ^Command command channel nil)))
            (finally (.close ^Closeable client) (.destroy ^Command command channel)))))
      (is (thrown? IOException (.createSubsystem factory nil))))))

(deftest malformed-subsystem-input-reports-one-failing-exit
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)
                factory (daemon/subsystem-factory fs)]
      (let [^Command command (.createSubsystem factory nil)
            exit (promise) calls (atom 0)
            out (ByteArrayOutputStream.)]
        (.setInputStream command (ByteArrayInputStream. (support/packet-bytes :version #(wire/write-u32! % 3))))
        (.setOutputStream command out)
        (.setErrorStream command (ByteArrayOutputStream.))
        (.setExitCallback command (reify ExitCallback
                                    (onExit [_ code message _]
                                      (swap! calls inc) (deliver exit [code message]))))
        (.start command nil nil)
        (is (= [1 "SFTP subsystem failed"] (deref exit 5000 ::timeout)))
        (.destroy command nil)
        (is (= 1 @calls))
        (is (zero? (.size out)))
        (is (empty? @(:commands factory)))))))

(deftest listener-start-stop-has-zero-ssh-connections
  (support/with-directory [root]
    (let [service (daemon/start! (config root))
          server ^SshServer (:server service)
          connection (command (:factory service) nil)
          stage (:stage (:fs service))]
      (try
        (is (.isStarted server))
        (is (pos? (.getPort server)))
        (is (empty? (.getActiveSessions server)))
        (client/create (:client connection) "/open")
        (.close ^Closeable service)
        (.close ^Closeable service)
        (is (not (.isStarted server)))
        (is (.isClosed server))
        (is (= 0 (:code (deref (:exit connection) 5000 ::timeout))))
        (is (stopped? connection))
        (is (empty? @(:commands (:factory service))))
        (is @(:closed (:fs service)))
        (is (not (Files/exists stage nofollow)))
        (finally (.close ^Closeable (:client connection)) (.close ^Closeable service))))))

(deftest cli-config-secrets-help-and-start-stop-without-connections
  (is (= {:help true} (cli/parse-args ["--help"])))
  (is (re-find #"Usage:" (with-out-str (cli/-main "--help"))))
  (doseq [args [["--password" "must-not-be-accepted"] ["--user"] ["--port" "1" "--port" "2"]]]
    (is (thrown? IllegalArgumentException (cli/parse-args args))))
  (support/with-directory [directory]
    (let [root (Files/createDirectory (.resolve directory "files") (make-array FileAttribute 0))
          host-key (key-file (.resolve directory "host-key") @pair)
          secret-file (private-file (.resolve directory "password") (str password "\n"))
          config-file (.resolve directory "daemon.edn")
          args ["--root" (str root) "--host-key" (str host-key) "--user" "alice"
                "--password-env" "SFTP_TEST_PASSWORD" "--port" "0"]
          config (cli/configuration args {"SFTP_TEST_PASSWORD" password})]
      (is (= password (get-in config [:users "alice"])))
      (is (= 0 (:port config)))
      (is (= password (daemon/read-secret secret-file)))
      (spit (str config-file) (pr-str {:root (str root) :host-key (str host-key) :port 0
                                       :users {"alice" {:password-file (str secret-file)}}}))
      (is (= config (cli/configuration ["--config" (str config-file)] {})))
      (cli/run! config (CountDownLatch. 0))
      (with-open [entries (Files/list root)]
        (is (zero? (.count entries))))
      (is (thrown? IllegalArgumentException
                   (cli/configuration ["--config" (str config-file) "--port" "0"] {})))
      (is (thrown? IllegalArgumentException
                   (daemon/create-daemon (cli/configuration args {}))))
      (spit (str config-file) "{:users #=(System/exit 1)}")
      (is (thrown? RuntimeException (cli/configuration ["--config" (str config-file)] {}))))))

(deftest generating-providers-are-rejected-before-loading
  (support/with-directory [root]
    (let [path (.resolve root "must-not-be-generated")]
      (is (thrown? IllegalArgumentException
                   (daemon/create-daemon
                    (assoc (config root) :key-provider (SimpleGeneratorHostKeyProvider. path)))))
      (is (not (Files/exists path nofollow))))))

(deftest disconnect-during-subsystem-creation-does-not-retain-a-command
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)
                factory (daemon/subsystem-factory fs)]
      (let [channel (proxy [ChannelSession] []
                      (addChannelListener [listener] (.channelClosed listener this nil)))
            command (.createSubsystem factory channel)]
        (is (empty? @(:commands factory)))
        (is (:finished? @(:state command)))
        (is (thrown? IllegalStateException (.start command channel nil)))))))

(deftest bind-failure-closes-the-new-backend-without-affecting-an-existing-listener
  (support/with-directory [first-root]
    (support/with-directory [second-root]
      (with-open [service (daemon/start! (config first-root))]
        (let [^SshServer server (:server service)]
          (is (thrown? IOException
                       (daemon/start! (assoc (config second-root) :port (.getPort server)))))
          (is (.isStarted server))
          (is (empty? (.getActiveSessions server)))
          (with-open [entries (Files/list second-root)]
            (is (zero? (.count entries)))))))))

(deftest cli-process-shutdown-cleans-up-without-any-ssh-connection
  (support/with-directory [directory]
    (let [root (Files/createDirectory (.resolve directory "files") (make-array FileAttribute 0))
          host-key (key-file (.resolve directory "host-key") @pair)
          secret-file (private-file (.resolve directory "password") password)
          config-file (.resolve directory "daemon.edn")]
      (spit (str config-file) (pr-str {:root (str root) :host-key (str host-key) :port 0
                                       :users {"alice" {:password-file (str secret-file)}}}))
      (let [process (.start (doto
                             (ProcessBuilder.
                              ^java.util.List [(str (System/getProperty "java.home") "/bin/java")
                                               "-cp" (System/getProperty "java.class.path")
                                               "clojure.main" "-m" "clojure-libs.protocols.sftp.daemon-main"
                                               "--config" (str config-file)])
                              (.redirectErrorStream true)))
            ready (promise)
            reader (doto
                    (Thread.
                     #(try
                        (with-open [reader (io/reader (.getInputStream process))]
                          (loop []
                            (when-let [line (.readLine ^java.io.BufferedReader reader)]
                              (when (.startsWith ^String line "SFTP daemon listening on ")
                                (deliver ready true))
                              (recur))))
                        (finally (deliver ready false))))
                     (.setDaemon true) (.start))]
        (try
          (is (= true (deref ready 15000 ::timeout)))
          (is (.isAlive process))
          (.destroy process)
          (is (.waitFor process 10000 TimeUnit/MILLISECONDS))
          (.join reader 5000)
          (with-open [entries (Files/list root)]
            (is (zero? (.count entries)) "The shutdown hook must wait for backend cleanup"))
          (finally
            (when (.isAlive process)
              (.destroyForcibly process)
              (.waitFor process 5000 TimeUnit/MILLISECONDS))
            (.join reader 5000)))))))

(deftest factory-close-waits-for-a-command-still-in-its-exit-callback
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)
                factory (daemon/subsystem-factory fs)]
      (let [^Command command (.createSubsystem factory nil)
            entered (promise) exited (promise) release (CountDownLatch. 1)]
        (.setInputStream command (ByteArrayInputStream. (byte-array 0)))
        (.setOutputStream command (ByteArrayOutputStream.))
        (.setExitCallback command
                          (reify ExitCallback
                            (onExit [_ _ _ _]
                              (deliver entered true)
                              (try (.await release)
                                   (catch InterruptedException _)
                                   (finally (deliver exited true))))))
        (.start command nil nil)
        (try
          (is (= true (deref entered 5000 ::timeout)))
          (.close ^Closeable factory)
          (is (= true (deref exited 0 ::timeout)))
          (is (not (.isAlive ^Thread (:thread @(:state command)))))
          (is (empty? @(:commands factory)))
          (finally (.countDown release) (.destroy command nil)))))))

(deftest callback-configuration-and-undersized-host-keys
  (support/with-directory [root]
    (with-open [service (daemon/create-daemon
                         (-> (config root)
                             (dissoc :users)
                             (assoc :usernames #{"alice"}
                                    :authenticate (fn [username secret _]
                                                    (and (= username "alice") (= secret password))))))]
      (let [^PasswordAuthenticator auth (.getPasswordAuthenticator ^SshServer (:server service))]
        (is (.authenticate auth "alice" password nil))
        (is (false? (.authenticate auth "other" password nil)))))
    (let [weak (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 1024)))]
      (is (thrown? IllegalArgumentException
                   (daemon/create-daemon
                    (assoc (config root) :key-provider (KeyPairProvider/wrap (into-array KeyPair [weak])))))))))
