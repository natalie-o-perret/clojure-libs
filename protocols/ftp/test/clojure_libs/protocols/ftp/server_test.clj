(ns clojure-libs.protocols.ftp.server-test
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.ftp.client :as client]
            [clojure-libs.protocols.ftp.config :as config]
            [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure-libs.protocols.ftp.integration-test :as fixture]
            [clojure-libs.protocols.ftp.server :as server]
            [clojure-libs.protocols.ftp.server.auth :as auth]
            [clojure-libs.protocols.ftp.server.fs :as fs]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io IOException OutputStream]
           [java.net InetAddress InetSocketAddress ServerSocket Socket]
           [java.nio.charset StandardCharsets]
           [org.apache.ftpserver.ftplet FileSystemFactory User UserManager]
           [org.apache.ftpserver.usermanager.impl BaseUser]))

(defn- observed-users [root attempts]
  (let [delegate (auth/static-users root [{:name "external" :password "external-secret" :write? true}])]
    (reify UserManager
      (getUserByName [_ name] (.getUserByName delegate name))
      (getAllUserNames [_] (.getAllUserNames delegate))
      (doesExist [_ name] (.doesExist delegate name))
      (authenticate [_ authentication]
        (swap! attempts inc)
        (.authenticate delegate authentication))
      (getAdminName [_] "")
      (isAdmin [_ _] false)
      (save [_ user] (.save delegate user))
      (delete [_ name] (.delete delegate name)))))

(deftest authentication-and-filesystem-hooks
  (fixture/with-temp
    (fn [root]
      (let [mount (io/file root "mount")
            _ (.mkdir mount)
            attempts (atom 0)
            opened (atom [])
            factory (fs/factory root)
            backend (reify FileSystemFactory
                      (createFileSystemView [_ user]
                        (swap! opened conj (.getName ^User user))
                        (.createFileSystemView factory
                                               (doto (BaseUser. ^User user)
                                                 (.setHomeDirectory (str mount))))))]
        (with-open [running (server/start! {:root root :port 0
                                            :user-manager (observed-users root attempts)
                                            :file-system-factory backend})]
          (is (thrown? clojure.lang.ExceptionInfo
                       (client/connect (merge (fixture/options running)
                                              {:user "external" :password "wrong"}))))
          (client/with-client [c (merge (fixture/options running)
                                        {:user "external" :password "external-secret"})]
            (is (fixture/upload c "custom.txt" "backend upload"))
            (is (= "backend upload" (fixture/download c "custom.txt")))
            (is (= ["custom.txt"] (mapv :name (client/list-files c))))
            (is (thrown? clojure.lang.ExceptionInfo (fixture/download c "../deps.edn"))))
          (is (= ["external"] @opened))
          (is (= 2 @attempts))
          (is (= "backend upload" (slurp (io/file mount "custom.txt"))))
          (is (not (.exists (io/file root "custom.txt")))))))))

(deftest custom-users-remain-confined-by-default-filesystem
  (fixture/with-temp
    (fn [base]
      (let [root (io/file base "root") outside (io/file base "outside")]
        (.mkdir root)
        (.mkdir outside)
        (spit (io/file outside "secret") "outside")
        (with-open [running (server/start! {:root root :port 0
                                            :user-manager (observed-users outside (atom 0))})]
          (is (thrown? clojure.lang.ExceptionInfo
                       (client/connect (merge (fixture/options running)
                                              {:user "external" :password "external-secret"})))))))))

(deftest invalid-extensions-fail-before-binding
  (fixture/with-temp
    (fn [root]
      (with-open [occupied (ServerSocket. 0)]
        (doseq [extension [{:user-manager {}} {:user-manager nil} {:file-system-factory identity}
                           {:file-system-factory nil} {:active? "true"} {:active? nil}
                           {:shutdown-timeout-ms -1} {:shutdown-timeout-ms 1.5}
                           {:shutdown-timeout-ms nil}
                           {:user-manager (observed-users root (atom 0)) :users fixture/users}]]
          (is (thrown? clojure.lang.ExceptionInfo
                       (server/start! (merge {:root root :port (.getLocalPort occupied)} extension))))))))
  (doseq [text ["[server]\nactive = 'true'" "[server]\nshutdown_timeout_ms = -1"
                "[server]\nshutdown_timeout_ms = 0.1" "[server]\nuser_manager = 'callback'"]]
    (is (thrown? clojure.lang.ExceptionInfo (config/parse text)))))

(deftest active-transfers-and-bounce-rejection
  (fixture/with-temp
    (fn [root]
      (with-open [target (ServerSocket. 0 1 (InetAddress/getByName "127.0.0.1"))]
        (with-open [running (server/start! {:root root :port 0 :users fixture/users})]
          (client/with-client [c (fixture/options running)]
            (is (= 501 (:code (client/command! c "PORT" (ftp/format-port "127.0.0.1" (.getLocalPort target))))))))
        (with-open [running (server/start! {:root root :port 0 :users fixture/users :active? true})]
          (client/with-client [c (fixture/options running)]
            (.enterLocalActiveMode c)
            (is (fixture/upload c "active.txt" "active transfer"))
            (is (= "active transfer" (fixture/download c "active.txt")))
            (is (= ["active.txt"] (mapv :name (client/list-files c))))
            (testing "actual EPRT transfer using the advertised listening socket"
              (.setSoTimeout target 3000)
              (is (= 200 (:code (client/command! c "EPRT" (ftp/format-eprt 1 "127.0.0.1" (.getLocalPort target))))))
              (is (= 150 (.sendCommand c "RETR" "active.txt")))
              (with-open [socket (.accept target)]
                (.setSoTimeout socket 3000)
                (is (= "active transfer" (slurp (.getInputStream socket)))))
              (is (.completePendingCommand c)))
            (doseq [[command argument]
                    [["PORT" (ftp/format-port "127.0.0.2" (.getLocalPort target))]
                     ["EPRT" (ftp/format-eprt 1 "127.0.0.2" (.getLocalPort target))]
                     ["PORT" (ftp/format-port "127.0.0.1" (:port (server/address running)))]
                     ["PORT" "127,0,0,1,0,21"] ["PORT" "127,0,0,1,0,0"]
                     ["PORT" "256,0,0,1,255,255"] ["PORT" "127,0,0,1,-1,1"]
                     ["PORT" "127,0,0,1,256,1"] ["PORT" "127,0,0,1,1,1,1"]
                     ["EPRT" "|1|127.0.0.1|21|"] ["EPRT" "|1|127.0.0.1|0|"]
                     ["EPRT" "|1|127.0.0.1|65536|"] ["EPRT" "|1|localhost|50000|"]
                     ["EPRT" "|2|127.0.0.1|50000|"] ["EPRT" "|3|127.0.0.1|50000|"]
                     ["EPRT" "|1|127.0.0.1|50000"] ["EPRT" "|1|127.0.0.1|-1|"]
                     ["EPRT" ".1.127.0.0.1.50000."] ["EPRT" "111127.0.0.11500001"]]]
              (is (= 501 (:code (client/command! c command argument))) (str command " " argument)))
            (is (client/noop! c))))))))

(defn- refused? [{:keys [host port]}]
  (try
    (with-open [socket (Socket.)] (.connect socket (InetSocketAddress. host port) 100))
    false
    (catch IOException _ true)))

(defn- await-refusal! [address]
  (let [deadline (+ (System/nanoTime) 2000000000)]
    (loop []
      (cond
        (refused? address) true
        (> (System/nanoTime) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(defn- write-text! [^OutputStream stream ^String text]
  (.write stream (.getBytes text StandardCharsets/UTF_8))
  (.flush stream))

(deftest graceful-session-drain
  (fixture/with-temp
    (fn [root]
      (with-open [running (server/start! {:root root :port 0 :users fixture/users :shutdown-timeout-ms 4000})]
        (let [c (client/connect (fixture/options running))
              stream (.storeFileStream c "draining.txt")]
          (try
            (is (thrown? clojure.lang.ExceptionInfo (server/shutdown! running -1)))
            (write-text! stream "before ")
            (let [shutdown (future (server/shutdown! running))]
              (is (await-refusal! (server/address running)))
              (is (= :waiting (deref shutdown 50 :waiting)))
              (write-text! stream "after")
              (.close stream)
              (is (.completePendingCommand c))
              (is (= "before after" (fixture/download c "draining.txt")))
              (client/close! c)
              (is (= true (deref shutdown 2000 :timeout)))
              (is (= "before after" (slurp (io/file root "draining.txt"))))
              (is (server/shutdown! running 0)))
            (finally
              (.close stream)
              (when (.isConnected c) (.disconnect c)))))))))

(deftest bounded-drain-expiry
  (fixture/with-temp
    (fn [root]
      (doseq [pending-accept? [false true]]
        (with-open [running (server/start! {:root root :port 0 :users fixture/users})]
          (let [c (client/connect (fixture/options running))
                idle (client/connect (fixture/options running))
                stream (when-not pending-accept? (.storeFileStream c "partial.txt"))]
            (try
              (if stream
                (write-text! stream "partial")
                (do (is (= 227 (:code (client/command! c "PASV"))))
                    (is (= 150 (.sendCommand c "STOR" "pending.txt")))))
              (let [start (System/nanoTime)]
                (is (= false (server/shutdown! running 100)))
                (is (< (/ (- (System/nanoTime) start) 1000000.0) 2000)))
              (is (refused? (server/address running)))
              (is (thrown? IOException (client/noop! idle)))
              (is (thrown? IOException (.completePendingCommand c)))
              (finally
                (when stream (.close ^OutputStream stream))
                (doseq [client [c idle]] (when (.isConnected client) (.disconnect client)))))))))))

(deftest immediate-stop-preempts-drain
  (fixture/with-temp
    (fn [root]
      (with-open [running (server/start! {:root root :port 0 :users fixture/users})]
        (let [c (client/connect (fixture/options running))
              shutdown (future (server/shutdown! running 10000))]
          (try
            (is (await-refusal! (server/address running)))
            (server/stop! running)
            (is (= true (deref shutdown 2000 :timeout)))
            (is (thrown? IOException (client/noop! c)))
            (finally (when (.isConnected c) (.disconnect c)))))))))

(deftest bounded-drain-interrupts-data-tls-handshake
  (fixture/with-temp
    (fn [base]
      (let [root (io/file base "root")
            _ (.mkdir root)
            keystore (fixture/make-keystore base)]
        (with-open [running (server/start! {:root root :port 0 :users fixture/users
                                            :tls {:mode :explicit :keystore keystore :password "test-password"}})]
          (let [c (client/connect (merge (fixture/options running)
                                         {:host "localhost" :tls :explicit
                                          :ssl-context (fixture/trusted-context keystore)}))
                port (ftp/parse-epsv-reply (client/command! c "EPSV"))]
            (try
              (with-open [_socket (Socket. "127.0.0.1" (int port))]
                (is (= 150 (.sendCommand c "STOR" "no-handshake.txt")))
                (let [start (System/nanoTime)]
                  (is (= false (server/shutdown! running 100)))
                  (is (< (/ (- (System/nanoTime) start) 1000000.0) 2000)))
                (is (refused? {:host "127.0.0.1" :port port}))
                (is (thrown? IOException (client/noop! c))))
              (finally (when (.isConnected c) (.disconnect c))))))))))
