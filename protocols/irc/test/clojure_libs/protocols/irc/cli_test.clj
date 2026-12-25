(ns clojure-libs.protocols.irc.cli-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.nio.file Path]
           [java.util.concurrent TimeUnit]))

(defn- start-process! [^Path dir command configuration]
  (let [path (.resolve dir (str command ".edn"))
        _ (spit (str path) (pr-str configuration))
        process (.start (doto (ProcessBuilder. ^java.util.List ["clojure" (str "-M:" command) (str path)])
                          (.directory (.toFile (.getParent dir)))
                          (.redirectErrorStream true)))
        ready (promise) lines (atom [])]
    (transport/thread! "irc-cli-output"
                       #(with-open [reader (io/reader (.getInputStream process))]
                          (doseq [line (line-seq reader)]
                            (swap! lines conj line)
                            (when-let [[_ port] (re-find #"listening on 127\.0\.0\.1:(\d+)" line)]
                              (deliver ready (Long/parseLong port))))
                          (deliver ready :ended)))
    {:process process :ready ready :lines lines}))

(defn- stop-process! [{:keys [^Process process]}]
  (.destroy process)
  (when-not (.waitFor process 5 TimeUnit/SECONDS)
    (.destroyForcibly process)
    (.waitFor process 5 TimeUnit/SECONDS)))

(defn- port! [process]
  (let [port (deref (:ready process) 30000 :timeout)]
    (when-not (integer? port) (throw (ex-info "CLI failed to listen" {:lines @(:lines process)}))) port))

(deftest actual-ircd-and-ircb-command-entry-points
  (let [dir (support/temp-dir)]
    (try
      (let [process (start-process! dir "ircd" {:server {:bind "127.0.0.1" :port 0 :name "cli.test"}})]
        (try
          (let [c (client/start! {:port (port! process) :nick "cliuser"})]
            (try
              (client/await-ready! c)
              (client/send-command! c "PING" "command-line-server")
              (is (= "command-line-server" (message/trailing (support/take-message! c (support/command? "PONG")))))
              (finally (client/close! c))))
          (finally (stop-process! process))))
      (let [upstream (server/start! {})
            process (start-process! dir "ircb"
                                    {:bouncer {:bind "127.0.0.1" :port 0 :allow-insecure-auth? true
                                               :users {"alice" {:password-hash (sasl/password-hash "cli-secret" 4)
                                                                :networks {"local" {:port (:port upstream) :nick "cliup" :channels ["#cli"]}}}}}})]
        (try
          (let [c (client/start! {:port (port! process) :nick "device" :password "alice/local:cli-secret" :allow-insecure-auth? true})]
            (try
              (client/await-ready! c)
              (support/take-message! c #(and (= "366" (:command %)) (= "#cli" (message/param % 1))))
              (client/send-command! c "PRIVMSG" "#cli" "through-the-cli")
              (is (= "through-the-cli" (message/trailing (support/take-message! c (support/text? "through-the-cli")))))
              (finally (client/close! c))))
          (finally (stop-process! process) (server/stop! upstream))))
      (finally (support/delete-temp! dir)))))
