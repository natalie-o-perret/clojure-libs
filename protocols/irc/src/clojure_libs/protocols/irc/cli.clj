(ns clojure-libs.protocols.irc.cli
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.bouncer :as bouncer]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.config :as config]
            [clojure-libs.protocols.irc.dcc :as dcc]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.xdcc :as xdcc]))

(defn download! [configuration]
  (let [{:keys [bot pack dest channel list? timeout-ms allow-private-dcc?]
         :or {dest "." timeout-ms 60000}} (:xdcc configuration)
        _ (when-not (and (message/valid-nick? bot) (pos? timeout-ms)
                         (or list? (and (integer? pack) (pos? pack))))
            (throw (ex-info "ircx needs a bot and a positive pack number or list flag" {})))
        c (client/start! (:client configuration))
        deadline (+ (System/nanoTime) (* timeout-ms 1000000))]
    (try
      (client/await-ready! c (min timeout-ms 10000))
      (when channel (client/send-command! c "JOIN" channel))
      (client/send! c (if list? (message/message "PRIVMSG" bot "XDCC LIST") (xdcc/request-message bot pack)))
      (loop [packs []]
        (let [remaining (quot (- deadline (System/nanoTime)) 1000000)]
          (when (and (not list?) (not (pos? remaining))) (throw (ex-info "Timed out waiting for DCC offer" {})))
          (if (not (pos? remaining)) packs
              (if-let [msg (client/receive! c (min 250 remaining))]
                (if (and (#{"NOTICE" "PRIVMSG"} (:command msg))
                         (= (message/casefold bot) (message/casefold (get-in msg [:prefix :nick] ""))))
                  (if list?
                    (recur (if-let [pack (xdcc/parse-list-notice (message/trailing msg))] (conj packs pack) packs))
                    (let [ctcp (dcc/decode-ctcp (message/trailing msg))]
                      (if (and (= "DCC" (:command ctcp)) (str/starts-with? (:args ctcp) "SEND "))
                        (let [offer (dcc/parse-send (:args ctcp))
                              session (dcc/receive! offer dest
                                                    (cond-> {:timeout-ms (int (max 1 remaining))}
                                                      allow-private-dcc? (assoc :allow-address? (constantly true))))]
                          (try (dcc/await! session (max 1 remaining))
                               (finally (dcc/cancel! session))))
                        (recur packs))))
                  (recur packs))
                (recur packs)))))
      (finally (client/close! c)))))

(defn -main [& [command path & extra]]
  (when (or extra (not (#{"ircd" "ircb" "ircx"} command))
            (and (not= command "ircd") (nil? path)))
    (throw (ex-info "Usage: clojure -M:ircd [config.edn|config.toml], -M:ircb config, or -M:ircx config" {})))
  (let [configuration (if path (config/load-config path) {:server {:bind "127.0.0.1" :port 6667}})]
    (if (= command "ircx")
      (prn (download! configuration))
      (let [options (get configuration (if (= command "ircd") :server :bouncer))
            _ (when-not options (throw (ex-info "Missing requested service configuration" {})))
            service ((if (= command "ircd") server/start! bouncer/start!) options)
            stop (if (= command "ircd") server/stop! bouncer/stop!)
            hook (Thread. ^Runnable #(stop service))]
        (.addShutdownHook (Runtime/getRuntime) hook)
        (try
          (println (str command " listening on " (get options :bind "127.0.0.1") ":" (:port service)))
          (flush)
          (let [result @(:done service)] (when (instance? Throwable result) (throw result)))
          (finally
            (stop service)
            (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _))))))))
