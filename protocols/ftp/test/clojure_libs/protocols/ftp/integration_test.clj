(ns clojure-libs.protocols.ftp.integration-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure-libs.protocols.ftp.client :as client]
            [clojure-libs.protocols.ftp.client.ftps :as ftps]
            [clojure-libs.protocols.ftp.config :as config]
            [clojure-libs.protocols.ftp.ftpd :as ftpd]
            [clojure-libs.protocols.ftp.server :as server]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream File OutputStream]
           [java.net InetSocketAddress Socket]
           [java.nio.charset StandardCharsets]
           [java.nio.file FileVisitOption Files Path]
           [java.security KeyStore]
           [java.util.concurrent TimeUnit]
           [javax.net.ssl SSLContext SSLException TrustManagerFactory]))

(defn with-temp [f]
  (let [base (.toPath (.getParentFile (io/file (io/resource "clojure_libs/protocols/ftp/integration_test.clj"))))
        path (Files/createTempDirectory base ".ftp-test-" (make-array java.nio.file.attribute.FileAttribute 0))]
    (try (f (.toFile path))
         (finally
           (with-open [paths (Files/walk path (make-array FileVisitOption 0))]
             (doseq [p (reverse (sort-by #(.getNameCount ^Path %) (iterator-seq (.iterator paths))))]
               (Files/delete ^Path p)))))))

(def users [{:name "alice" :password "test-password" :write? true}
            {:name "reader" :password "read-password"}])

(defn options [running]
  (merge (server/address running) {:user "alice" :password "test-password"
                                   :read-timeout-ms 5000 :data-timeout-ms 5000}))

(defn upload [client path text]
  (with-open [input (ByteArrayInputStream. (.getBytes ^String text StandardCharsets/UTF_8))]
    (client/upload! client path input)))

(defn download
  ([client path] (download client path {}))
  ([client path options]
   (with-open [output (ByteArrayOutputStream.)]
     (client/download! client path output options)
     (.toString output StandardCharsets/UTF_8))))

(deftest ftp-loopback
  (with-temp
    (fn [root]
      (with-open [running (server/start! {:root root :port 0 :users users :banner "Test FTP"})]
        (client/with-client [c (options running)]
          (is (= "/" (client/pwd c)))
          (is (client/noop! c))
          (is (seq (client/features c)))
          (is (client/supports? c "SIZE"))
          (is (client/mkdir! c "pub"))
          (is (client/cwd! c "pub"))
          (is (= "/pub" (client/pwd c)))
          (is (upload c "hello.txt" "hello\nworld\u0000\u00e9"))
          (is (= "hello\nworld\u0000\u00e9" (download c "hello.txt")))
          (is (= "world\u0000\u00e9" (download c "hello.txt" {:offset 6})))
          (with-open [input (ByteArrayInputStream. (.getBytes "!" StandardCharsets/UTF_8))]
            (is (client/upload! c "hello.txt" input {:append? true})))
          (is (= "hello\nworld\u0000\u00e9!" (download c "hello.txt")))
          (is (= 15 (client/size c "hello.txt")))
          (is (re-matches #"[0-9]{14}(?:\.[0-9]+)?" (client/mdtm c "hello.txt")))
          (is (= #{"hello.txt"} (set (map :name (client/list-files c)))))
          (is (= #{"hello.txt"} (set (map :name (client/mlsd c)))))
          (is (client/rename! c "hello.txt" "caf\u00e9 file.txt"))
          (is (= ["caf\u00e9 file.txt"] (mapv :name (client/list-files c))))
          (is (= "hello\nworld\u0000\u00e9!" (download c "caf\u00e9 file.txt")))
          (is (client/delete! c "caf\u00e9 file.txt"))
          (is (client/cdup! c))
          (is (client/rmdir! c "pub"))
          (is (empty? (client/list-files c)))
          (is (thrown? clojure.lang.ExceptionInfo (client/command! c "NOOP" "\r\nDELE x")))
          (is (client/noop! c)))
        (testing "PASV fallback and unauthenticated construction"
          (let [c (client/connect (assoc (server/address running) :disable-epsv? true))]
            (try
              (is (client/login! c "ALICE" "test-password"))
              (is (empty? (client/list-files c)))
              (finally (client/close! c)))))
        (testing "wrong credentials and anonymous login are rejected"
          (doseq [credentials [{:user "alice" :password "wrong"}
                               {:user "anonymous" :password "anything"}
                               {:user "nobody" :password "anything"}]]
            (is (thrown? clojure.lang.ExceptionInfo
                         (client/connect (merge (options running) credentials))))))
        (testing "read-only users cannot upload, rename, delete, mkdir or change timestamps"
          (spit (io/file root "existing") "secret")
          (client/with-client [c (merge (options running) {:user "reader" :password "read-password"})]
            (is (= "secret" (download c "existing")))
            (is (thrown? clojure.lang.ExceptionInfo (upload c "blocked" "x")))
            (is (thrown? clojure.lang.ExceptionInfo (client/mkdir! c "blocked")))
            (is (thrown? clojure.lang.ExceptionInfo (client/rename! c "existing" "moved")))
            (is (thrown? clojure.lang.ExceptionInfo (client/delete! c "existing")))
            (is (>= (:code (client/command! c "MFMT" "20200101000000 existing")) 400))))))))

(deftest root-isolation
  (with-temp
    (fn [base]
      (let [root (io/file base "root") outside (io/file base "outside")]
        (.mkdir root)
        (.mkdir outside)
        (spit (io/file outside "secret") "outside")
        (Files/createSymbolicLink (.toPath (io/file root "link")) (.toPath outside)
                                  (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createSymbolicLink (.toPath (io/file root "file-link")) (.toPath (io/file outside "secret"))
                                  (make-array java.nio.file.attribute.FileAttribute 0))
        (with-open [running (server/start! {:root root :port 0 :users users})]
          (client/with-client [c (options running)]
            (doseq [path ["../outside/secret" "/../../outside/secret" "link/secret" "file-link"]]
              (is (thrown? clojure.lang.ExceptionInfo (download c path)))
              (is (thrown? clojure.lang.ExceptionInfo (upload c path "overwrite"))))
            (is (thrown? clojure.lang.ExceptionInfo (client/cwd! c "link")))
            (is (thrown? clojure.lang.ExceptionInfo (client/mkdir! c "link/new")))
            (is (thrown? clojure.lang.ExceptionInfo (client/delete! c "file-link")))
            (is (empty? (client/list-files c)))
            (upload c "local" "local")
            (is (thrown? clojure.lang.ExceptionInfo (client/rename! c "local" "link/stolen")))
            (is (thrown? clojure.lang.ExceptionInfo (client/rename! c "/" "/new-root")))
            (is (= "local" (download c "local")))
            (is (client/cwd! c "../../.."))
            (is (= "/" (client/pwd c)))))
        (is (= "outside" (slurp (io/file outside "secret"))))
        (is (not (.exists (io/file outside "new"))))
        (is (not (.exists (io/file outside "stolen"))))))))

(deftest per-user-home-and-shutdown
  (with-temp
    (fn [root]
      (.mkdir (io/file root "alice"))
      (spit (io/file root "private") "not in alice home")
      (let [running (server/start! {:root root :port 0
                                    :users [{:name "alice" :password "test-password" :home "alice"}]})
            c (client/connect (options running))
            {:keys [host port]} (server/address running)]
        (try
          (is (empty? (client/list-files c)))
          (is (thrown? clojure.lang.ExceptionInfo (download c "../private")))
          (server/stop! running)
          (server/stop! running)
          (is (thrown? java.io.IOException (client/noop! c)))
          (is (thrown? java.io.IOException
                       (with-open [socket (Socket.)] (.connect socket (InetSocketAddress. host port) 500))))
          (finally
            (when (.isConnected c) (.disconnect c))
            (server/stop! running)))))))

(defn make-keystore [root]
  (let [keystore (io/file root "server.p12")
        keytool (str (System/getProperty "java.home") File/separator "bin" File/separator "keytool")
        result (shell/sh keytool "-genkeypair" "-alias" "server" "-keyalg" "RSA" "-keysize" "2048"
                         "-validity" "2" "-dname" "CN=localhost" "-ext" "SAN=dns:localhost"
                         "-storetype" "PKCS12" "-keystore" (str keystore)
                         "-storepass" "test-password" "-keypass" "test-password" "-noprompt")]
    (when-not (zero? (:exit result)) (throw (ex-info "keytool failed" result)))
    keystore))

(defn trusted-context [keystore]
  (let [store (KeyStore/getInstance "PKCS12")
        trust (TrustManagerFactory/getInstance (TrustManagerFactory/getDefaultAlgorithm))
        context (SSLContext/getInstance "TLS")]
    (with-open [input (io/input-stream keystore)] (.load store input (.toCharArray "test-password")))
    (.init trust store)
    (.init context nil (.getTrustManagers trust) nil)
    context))

(deftest ftps-loopback-and-validation
  (with-temp
    (fn [base]
      (let [root (io/file base "root")
            _ (.mkdir root)
            keystore (make-keystore base)
            context (trusted-context keystore)]
        (doseq [mode [:explicit :implicit]]
          (testing (str mode)
            (with-open [running (server/start! {:root root :host "127.0.0.1" :port 0 :users users :active? true
                                                :tls {:mode mode :keystore keystore :password "test-password"}})]
              (let [options (assoc (options running) :tls mode :host "localhost" :ssl-context context)]
                (is (thrown? SSLException (ftps/connect (dissoc options :ssl-context))))
                (is (thrown? SSLException (ftps/connect (assoc options :host "127.0.0.1"))))
                (client/with-client [c options]
                  (is (.isEndpointCheckingEnabled c))
                  (is (upload c "secure.txt" "encrypted data"))
                  (is (= "encrypted data" (download c "secure.txt")))
                  (is (= ["secure.txt"] (mapv :name (client/list-files c))))
                  (is (thrown? SSLException (client/command! c "CCC")))
                  (is (= 534 (:code (client/reply c))))
                  (is (= 200 (:code (client/command! c "PROT" "C"))))
                  (is (thrown? clojure.lang.ExceptionInfo (download c "secure.txt")))
                  (is (= 200 (:code (client/command! c "PROT" "P"))))
                  (is (= "encrypted data" (download c "secure.txt")))
                  (.enterLocalActiveMode c)
                  (is (upload c "active-secure.txt" "encrypted active data"))
                  (is (= "encrypted active data" (download c "active-secure.txt")))
                  (is (= #{"secure.txt" "active-secure.txt"} (set (map :name (client/list-files c)))))
                  (client/delete! c "active-secure.txt")))
              (when (= mode :explicit)
                (is (thrown? clojure.lang.ExceptionInfo
                             (client/connect (options running))))))))))))

(deftest configuration-and-cli
  (is (= {:host "::1" :port 0} (server/parse-listen "[::1]:0")))
  (is (= {:config "file" :addr "localhost:0"} (ftpd/parse-args ["--config" "file" "--addr" "localhost:0"])))
  (is (= {:help? true} (ftpd/parse-args ["--help"])))
  (doseq [args [[] ["--config"] ["--unknown" "x"] ["--config" "x" "--config" "y"]]]
    (is (thrown? clojure.lang.ExceptionInfo (ftpd/parse-args args))))
  (doseq [toml ["[invalid" "unknown = true" "[server]\nwrong = true"
                "[[users]]\nname='x'\nwrite='yes'" "[tls]\nmode='insecure'"]]
    (is (thrown? clojure.lang.ExceptionInfo (config/parse toml))))
  (with-temp
    (fn [root]
      (doseq [options [{:root root :users []} {:root root :users [{:name "a" :password ""}]}
                       {:root root :users [{:name "anonymous" :password "x" :write? true}]}
                       {:root root :users [{:name "a" :password "x" :home ".."}]}
                       {:root root :users [{:name "a" :password "x" :write? "false"}]}
                       {:root root :users users :passive-port-start 50000 :passive-port-end 40000}]]
        (is (thrown? clojure.lang.ExceptionInfo (server/start! options))))
      (let [path (io/file root "ftpd.toml")
            text (str "root = " (pr-str (str root)) "\n"
                      "[server]\nlisten = '127.0.0.1:0'\nbanner = 'TOML test'\n"
                      "active = true\nshutdown_timeout_ms = 3000\n"
                      "[[users]]\nname = 'alice'\npassword = 'test-password'\nwrite = true\n")]
        (spit path text)
        (is (= true (-> (config/load-file path) :users first :write?)))
        (is (= true (:active? (config/load-file path))))
        (is (= 3000 (:shutdown-timeout-ms (config/load-file path))))
        (with-open [running (server/start! (config/parse text))]
          (is (pos? (:port (server/address running))))
          (client/with-client [c (options running)] (is (= "/" (client/pwd c)))))
        (testing "the real ftpd process listens, serves files, and exits on SIGTERM"
          (let [process (.start (ProcessBuilder.
                                 ^java.util.List [(str (System/getProperty "java.home") "/bin/java")
                                                  "-cp" (System/getProperty "java.class.path")
                                                  "clojure.main" "-m" "clojure-libs.protocols.ftp.ftpd"
                                                  "--config" (str path) "--addr" "127.0.0.1:0"]))
                greeting (future
                           (with-open [reader (io/reader (.getInputStream process))]
                             (.readLine reader)))]
            (try
              (let [line (deref greeting 20000 :timeout)]
                (is (string? line))
                (when (string? line)
                  (let [[_ port] (re-matches #"ftpd listening on 127\.0\.0\.1:([0-9]+)" line)]
                    (is (some? port))
                    (when port
                      (client/with-client [c {:host "127.0.0.1" :port (Long/parseLong port)
                                              :user "alice" :password "test-password"}]
                        (.enterLocalActiveMode c)
                        (is (upload c "cli-file" "from CLI"))
                        (is (= "from CLI" (download c "cli-file")))
                        (with-open [stream (.storeFileStream c "during-shutdown")]
                          (.write ^OutputStream stream (.getBytes "before " StandardCharsets/UTF_8))
                          (.flush ^OutputStream stream)
                          (.destroy process)
                          (is (not (.waitFor process 100 TimeUnit/MILLISECONDS)))
                          (.write ^OutputStream stream (.getBytes "after" StandardCharsets/UTF_8)))
                        (is (.completePendingCommand c))
                        (is (= "before after" (slurp (io/file root "during-shutdown")))))))))
              (finally
                (.destroy process)
                (when-not (.waitFor process 10 TimeUnit/SECONDS)
                  (.destroyForcibly process)
                  (.waitFor process))
                (is (not (.isAlive process)))))))))))
