(ns clojure-libs.protocols.sftp.daemon-main
  "SFTP-only SSH daemon CLI. Password values never belong in command arguments."
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure-libs.protocols.sftp.daemon :as daemon])
  (:import [java.io Closeable PushbackReader]
           [java.util.concurrent CountDownLatch]
           [org.apache.sshd.server SshServer]))

(def usage
  (str "Usage: clojure -M:daemon --root DIR --host-key FILE --user NAME\n"
       "       (--password-env VARIABLE | --password-file FILE)\n"
       "       [--host ADDRESS] [--port PORT]\n"
       "   or: clojure -M:daemon --config FILE.edn\n"
       "Host defaults to 127.0.0.1, port to 2022. No default credentials.\n"
       "Host keys and password files must already exist with mode 0600 or 0400.\n"
       "EDN users map names to {:password-env VARIABLE} or {:password-file FILE}."))

(def ^:private options
  {"--config" :config "--root" :root "--host-key" :host-key "--user" :user
   "--password-env" :password-env "--password-file" :password-file
   "--host" :host "--port" :port})

(defn parse-args [args]
  (if (= ["--help"] (vec args))
    {:help true}
    (loop [remaining (seq args) result {}]
      (if-let [option (first remaining)]
        (let [key (get options option) value (second remaining)]
          (when-not (and key value (not (contains? result key)))
            (throw (IllegalArgumentException. "Unknown, duplicate or incomplete option. Use --help")))
          (recur (nnext remaining) (assoc result key value)))
        result))))

(defn- read-config [file]
  (when (> (.length (io/file file)) 65536)
    (throw (IllegalArgumentException. "Configuration file is too large")))
  (with-open [reader (PushbackReader. (io/reader file))]
    (let [config (edn/read {:eof ::end} reader)]
      (when-not (and (map? config) (= ::end (edn/read {:eof ::end} reader)))
        (throw (IllegalArgumentException. "Expected one EDN configuration map")))
      config)))

(defn- credentials [users getenv]
  (when-not (and (map? users) (seq users))
    (throw (IllegalArgumentException. "An explicit users map is required")))
  (into {}
        (map (fn [[username source]]
               (when-not (and (map? source) (= 1 (count source))
                              (or (string? (:password-env source)) (string? (:password-file source))))
                 (throw (IllegalArgumentException. "Each user needs one password-env or password-file source")))
               [username (if-let [variable (:password-env source)]
                           (getenv variable)
                           (daemon/read-secret (:password-file source)))]) users)))

(defn configuration
  "Resolve CLI or EDN configuration. getenv is injectable without changing the environment."
  ([args] (configuration args #(System/getenv %)))
  ([args getenv]
   (let [options (parse-args args)]
     (when (:help options) (throw (IllegalArgumentException. "Help is not a daemon configuration")))
     (when (and (:config options) (not= 1 (count options)))
       (throw (IllegalArgumentException. "Use either --config or individual options")))
     (let [config (if-let [file (:config options)]
                    (read-config file)
                    (let [{:keys [user password-env password-file]} options]
                      (when (or (nil? user) (= (some? password-env) (some? password-file)))
                        (throw (IllegalArgumentException. "Provide --user and exactly one password source")))
                      (assoc (dissoc options :user :password-env :password-file)
                             :users {user (if password-env {:password-env password-env}
                                              {:password-file password-file})})))
           config (if-let [port (:port config)]
                    (assoc config :port (if (string? port)
                                          (try (Long/parseLong port)
                                               (catch NumberFormatException _
                                                 (throw (IllegalArgumentException. "Invalid port"))))
                                          port))
                    config)]
       (when (some #(contains? config %) [:authenticate :usernames :key-provider])
         (throw (IllegalArgumentException. "Callbacks and key providers belong in the library API, not EDN")))
       (assoc config :users (credentials (:users config) getenv))))))

(defn run!
  "Run until stop-signal fires. The CLI uses the JVM shutdown hook, not SSH traffic."
  [config ^CountDownLatch stop-signal]
  (with-open [^Closeable service (daemon/start! config)]
    (let [^SshServer server (:server service)]
      (binding [*out* *err*]
        (println "SFTP daemon listening on" (str (.getHost server) ":" (.getPort server)))))
    (.await stop-signal)))

(defn -main [& args]
  (if (:help (parse-args args))
    (println usage)
    (let [config (configuration args)
          signal (CountDownLatch. 1)
          stopped (CountDownLatch. 1)
          hook (Thread. (fn [] (.countDown signal) (.await stopped)) "sftp-daemon-shutdown")]
      (.addShutdownHook (Runtime/getRuntime) hook)
      (try (run! config signal)
           (finally
             (.countDown stopped)
             (try (.removeShutdownHook (Runtime/getRuntime) hook)
                  (catch IllegalStateException _)))))))
