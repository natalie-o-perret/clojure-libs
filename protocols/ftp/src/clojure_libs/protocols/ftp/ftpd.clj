(ns clojure-libs.protocols.ftp.ftpd
  (:require [clojure-libs.protocols.ftp.config :as config]
            [clojure-libs.protocols.ftp.server :as server])
  (:import [java.util.concurrent CountDownLatch]))

(def usage "Usage: clojure -M:ftpd --config ftpd.toml [--addr host:port] [--root directory]")

(defn parse-args [args]
  (if (= ["--help"] (vec args))
    {:help? true}
    (loop [args args options {}]
      (if (empty? args)
        (do (when-not (:config options) (throw (ex-info "--config is required" {}))) options)
        (let [[flag value & more] args
              key ({"--config" :config "-config" :config "--addr" :addr "-addr" :addr
                    "--root" :root "-root" :root} flag)]
          (when-not (and key value (not (contains? options key)))
            (throw (ex-info "Invalid or repeated ftpd option" {})))
          (recur more (assoc options key value)))))))

(defn -main [& args]
  (try
    (let [{:keys [help? config addr root]} (parse-args args)]
      (if help?
        (println usage)
        (let [options (cond-> (clojure-libs.protocols.ftp.config/load-file config)
                        addr (dissoc :listen)
                        addr (merge (server/parse-listen addr))
                        root (assoc :root root))
              stopped (CountDownLatch. 1)
              running (server/start! options)
              hook (Thread. ^Runnable (fn []
                                        (try (server/shutdown! running)
                                             (finally (.countDown stopped)))))]
          (.addShutdownHook (Runtime/getRuntime) hook)
          (try
            (let [{:keys [host port]} (server/address running)]
              (println (str "ftpd listening on " host ":" port))
              (flush))
            (.await stopped)
            (finally
              (server/stop! running)
              (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _)))))))
    (catch Exception error
      (binding [*out* *err*] (println (str "ftpd: " (.getMessage error))) (println usage))
      (System/exit 1))))
