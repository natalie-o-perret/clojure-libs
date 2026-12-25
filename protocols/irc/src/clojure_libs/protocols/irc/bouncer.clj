(ns clojure-libs.protocols.irc.bouncer
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.history :as history]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.mode :as mode]
            [clojure-libs.protocols.irc.router :as router]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net Socket]
           [java.time Instant]))

(def capabilities #{"server-time" "message-tags" "echo-message" "multi-prefix" "batch" "draft/chathistory"})
(def forwardable #{"JOIN" "PART" "PRIVMSG" "NOTICE" "TAGMSG" "TOPIC" "MODE" "WHOIS" "WHO" "NAMES" "LIST"
                   "INVITE" "KICK" "AWAY" "MOTD" "TIME" "VERSION" "ISON" "NICK"})

(defn- send-down! [runtime id msg]
  (when-let [{:keys [peer caps]} (get @(:connections runtime) id)]
    (when-not (and (= "TAGMSG" (:command msg)) (not (caps "message-tags")))
      (try (let [msg (if (and (= "353" (:command msg)) (not (caps "multi-prefix")))
                       (update msg :params assoc 3 (str/replace (message/param msg 3) #"([@+%&~])[@+%&~]+" "$1")) msg)]
             (transport/send! peer (router/render msg caps)))
           (catch Exception _ (transport/close-peer! peer))))))

(defn- server-msg [runtime command params]
  {:prefix {:nick (get-in runtime [:config :name] "bouncer.local")} :command command :params (vec params)})

(defn- numeric! [runtime id code & params]
  (send-down! runtime id (server-msg runtime code (into [(get-in @(:connections runtime) [id :nick] "*")] params))))

(defn- bare-nick [s] (str/replace s #"^[@+%&~]+" ""))
(defn- remove-name [names nick]
  (set (remove #(= (message/casefold (bare-nick %)) (message/casefold nick)) names)))

(defn- put-name [names nick] (conj (remove-name names (bare-nick nick)) nick))

(defn- track-channel [session msg]
  (let [command (:command msg) sender (get-in msg [:prefix :nick] "")
        own? (= (message/casefold sender) (message/casefold (:nick session)))
        target (message/param msg 0) key (message/casefold target)]
    (case command
      "JOIN" (if own?
               (-> session (assoc :prefix (:prefix msg))
                   (assoc-in [:channels key] {:name target :topic "" :names #{sender}}))
               (if (contains? (:channels session) key)
                 (update-in session [:channels key :names] conj sender) session))
      "PART" (if own? (update session :channels dissoc key)
                 (if (contains? (:channels session) key)
                   (update-in session [:channels key :names] remove-name sender) session))
      "KICK" (if (= (message/casefold (message/param msg 1)) (message/casefold (:nick session)))
               (update session :channels dissoc key)
               (if (contains? (:channels session) key)
                 (update-in session [:channels key :names] remove-name (message/param msg 1)) session))
      "TOPIC" (if (contains? (:channels session) key)
                (assoc-in session [:channels key :topic] (message/param msg 1)) session)
      "332" (let [key (message/casefold (message/param msg 1))]
              (if (contains? (:channels session) key)
                (assoc-in session [:channels key :topic] (message/param msg 2)) session))
      "353" (let [key (message/casefold (message/param msg 2))]
              (if (contains? (:channels session) key)
                (update-in session [:channels key :names] #(reduce put-name % (str/split (message/trailing msg) #" +"))) session))
      "MODE" (if (contains? (:channels session) key)
               (reduce
                (fn [s {:keys [mode add? arg]}]
                  (if (and (#{\o \v} mode) arg)
                    (update-in s [:channels key :names]
                               (fn [names]
                                 (set (map (fn [name]
                                             (if (= (message/casefold (bare-nick name)) (message/casefold arg))
                                               (let [flags (set (subs name 0 (- (count name) (count (bare-nick name)))))
                                                     flags ((if add? conj disj) flags (if (= mode \o) \@ \+))]
                                                 (str (apply str (filter flags "~&@%+")) (bare-nick name))) name)) names)))) s))
                session (mode/parse (message/param msg 1) (drop 2 (:params msg)))) session)
      "QUIT" (update session :channels (fn [channels]
                                         (into {} (for [[key channel] channels]
                                                    [key (update channel :names remove-name sender)]))))
      "NICK" (let [nick (message/param msg 0)
                   session (cond-> session own? (-> (assoc :nick nick) (update :prefix assoc :nick nick)))]
               (update session :channels
                       (fn [channels]
                         (into {} (for [[key channel] channels]
                                    [key (update channel :names
                                                 (fn [names]
                                                   (set (map #(if (= (message/casefold (bare-nick %)) (message/casefold sender))
                                                                (str (subs % 0 (- (count %) (count (bare-nick %)))) nick) %) names))))])))))
      session)))

(defn- echo-match? [pending msg]
  (= (select-keys (:message pending) [:command :params]) (select-keys msg [:command :params])))

(defn- stamp-message [msg]
  (let [stamped (update msg :tags #(merge {"time" (str (Instant/now))} %))]
    (try (message/format stamped) stamped
         (catch clojure.lang.ExceptionInfo _ msg))))

(defn- upstream-message! [runtime session-key upstream msg]
  (locking (:lock runtime)
    (when (and (not @(:stopped? runtime)) (get @(:sessions runtime) session-key))
      (let [session (get @(:sessions runtime) session-key) command (:command msg)]
        (cond
          (= command "001")
          (do
            (when-not (= (:nick session) (message/param msg 0))
              (doseq [id (:downstreams session)]
                (send-down! runtime id {:prefix (or (:prefix session) {:nick (:nick session)})
                                        :command "NICK" :params [(message/param msg 0)]})
                (swap! (:connections runtime) assoc-in [id :nick] (message/param msg 0))))
            (swap! (:sessions runtime) update session-key assoc :nick (message/param msg 0) :channels {} :pending [] :initial-motd? true)
            (doseq [channel (vals (:desired session))] (client/send-command! upstream "JOIN" channel)))

          (and (:initial-motd? session) (#{"375" "372" "376" "422"} command))
          (when (#{"376" "422"} command)
            (swap! (:sessions runtime) assoc-in [session-key :initial-motd?] false))

          :else
          (when-not (or (#{"CAP" "AUTHENTICATE" "PING" "PONG" "002" "003" "004" "005"
                           "BATCH" "AWAY" "ACCOUNT" "CHGHOST" "SETNAME"
                           "900" "903" "904" "905" "906" "907"} command)
                        (and (= command "INVITE") (not= (message/casefold (message/param msg 0)) (message/casefold (:nick session)))))
            (let [old-nick (:nick session)
                  msg (if (= command "JOIN") (update msg :params #(vec (take 1 %))) msg)
                  session (track-channel session msg)
                  _ (when (or (> (count (:channels session)) (get-in runtime [:config :max-channels-per-network] 32))
                              (some #(> (count (:names %)) 4096) (vals (:channels session))))
                      (throw (ex-info "Upstream channel state exceeds bouncer limits" {})))
                  own? (= (message/casefold (get-in msg [:prefix :nick] "")) (message/casefold (:nick session)))
                  pending (when (and own? (#{"PRIVMSG" "NOTICE" "TAGMSG"} command))
                            (first (filter #(echo-match? % msg) (:pending session))))
                  session (if pending (update session :pending #(vec (remove (fn [p] (= (:id p) (:id pending))) %))) session)
                  msg (if (#{"PRIVMSG" "NOTICE"} command)
                        (stamp-message msg) msg)]
              (swap! (:sessions runtime) assoc session-key session)
              (when (and (= command "NICK")
                         (= (message/casefold old-nick) (message/casefold (get-in msg [:prefix :nick] ""))))
                (doseq [id (:downstreams session)]
                  (swap! (:connections runtime) assoc-in [id :nick] (:nick session))))
              (when (#{"PRIVMSG" "NOTICE"} command)
                (let [target (message/param msg 0)
                      target (if (or own? (message/valid-channel? target)) target (get-in msg [:prefix :nick]))
                      time (try (Instant/parse (get-in msg [:tags "time"])) (catch Exception _ (Instant/now)))]
                  (history/push! (:history session) {:time time :target (message/casefold target) :message msg})))
              (doseq [id (:downstreams session)
                      :let [down (get @(:connections runtime) id)]
                      :when (or (not= id (:origin pending)) ((:caps down #{}) "echo-message"))]
                (send-down! runtime id msg)))))))))

(defn- ensure-upstream! [runtime user network]
  (let [key [user network]]
    (when-not (contains? @(:sessions runtime) key)
      (let [config (get-in runtime [:config :users user :networks network])
            desired (into {} (map #(vector (message/casefold %) %) (:channels config)))
            session {:nick (:nick config "clojure") :channels {} :desired desired :pending [] :initial-motd? true
                     :downstreams #{} :history (history/ring (get-in runtime [:config :history-limit] 500))}]
        (swap! (:sessions runtime) assoc key session)
        (let [upstream (client/start! (-> config
                                          (dissoc :channels)
                                          (assoc :auto-reconnect? true
                                                 :requested-caps ["echo-message" "server-time" "message-tags" "multi-prefix"]
                                                 :on-message (fn [upstream msg]
                                                               (try (upstream-message! runtime key upstream msg)
                                                                    (catch Exception e
                                                                      (when-let [peer (:peer @(:state upstream))] (transport/close-peer! peer))
                                                                      (throw e)))))))]
          (swap! (:sessions runtime) assoc-in [key :client] upstream))))
    key))

(defn- replay! [runtime id session]
  (doseq [[_ {:keys [name topic names]}] (sort-by key (:channels session))]
    (send-down! runtime id {:prefix (or (:prefix session) {:nick (:nick session) :user "bouncer" :host "localhost"})
                            :command "JOIN" :params [name]})
    (when (seq topic) (numeric! runtime id "332" name topic))
    (doseq [chunk (partition-all 8 (sort names))]
      (numeric! runtime id "353" "=" name (str/join " " chunk)))
    (numeric! runtime id "366" name "End of NAMES"))
  (doseq [entry (take-last (get-in runtime [:config :replay-limit] 50) (history/snapshot (:history session)))]
    (send-down! runtime id (:message entry))))

(defn- register! [runtime id]
  (let [{:keys [nick user registered? cap? identity peer]} (get @(:connections runtime) id)]
    (when (and (not @(:stopped? runtime)) nick user (not registered?) (not cap?))
      (if-not identity
        (do (numeric! runtime id "464" "Bouncer authentication required") (transport/close-peer! peer))
        (let [[account network] identity
              key (ensure-upstream! runtime account network)
              session (get @(:sessions runtime) key)]
          (swap! (:connections runtime) update id assoc :registered? true :session-key key :nick (:nick session))
          (swap! (:sessions runtime) update-in [key :downstreams] conj id)
          (numeric! runtime id "001" (str "Connected to " network " through the bouncer"))
          (numeric! runtime id "376" "End of MOTD")
          (replay! runtime id session))))))

(defn- authenticate! [runtime id value]
  (let [down (get @(:connections runtime) id)]
    (if (or (:registered? down)
            (not (or (get-in down [:peer :tls?]) (get-in runtime [:config :allow-insecure-auth?]))))
      (do (numeric! runtime id "464" "Authentication unavailable") (transport/close-peer! (:peer down)))
      (let [[identity password] (str/split value #":" 2)
            [account network extra] (str/split identity #"/" -1)
            account (message/lower-case account)
            user (get-in runtime [:config :users account])
            valid? (and password (nil? extra)
                        (sasl/password-matches? password (or (:password-hash user) (:dummy-password-hash runtime)))
                        (contains? (:networks user) network))]
        (if valid?
          (swap! (:connections runtime) assoc-in [id :identity] [account network])
          (do (numeric! runtime id "464" "Invalid bouncer credentials") (transport/close-peer! (:peer down))))))))

(defn- cap! [runtime id msg]
  (let [down (get @(:connections runtime) id) target (:nick down "*")
        respond #(send-down! runtime id (server-msg runtime "CAP" [target %1 %2]))]
    (case (message/param msg 0)
      "LS" (do (when-not (:registered? down) (swap! (:connections runtime) assoc-in [id :cap?] true))
               (respond "LS" (str/join " " (sort capabilities))))
      "LIST" (respond "LIST" (str/join " " (sort (:caps down))))
      "REQ" (let [requested (str/split (message/param msg 1) #" +")]
              (if (every? #(capabilities (str/replace % #"^-" "")) requested)
                (do (doseq [cap requested]
                      (swap! (:connections runtime) update-in [id :caps]
                             (if (str/starts-with? cap "-") disj conj) (str/replace cap #"^-" "")))
                    (respond "ACK" (str/join " " requested)))
                (respond "NAK" (str/join " " requested))))
      "END" (swap! (:connections runtime) assoc-in [id :cap?] false)
      (numeric! runtime id "410" (message/param msg 0) "Invalid CAP subcommand"))))

(defn- forward! [runtime id msg]
  (let [down (get @(:connections runtime) id) key (:session-key down)
        session (get @(:sessions runtime) key) upstream (:client session)]
    (if-not (= :registered (:status @(:state upstream)))
      (numeric! runtime id "263" (:command msg) "Upstream is reconnecting")
      (try
        (let [msg (cond-> (dissoc msg :prefix :tags)
                    ((:caps down) "message-tags")
                    (assoc :tags (into {} (filter #(str/starts-with? (clojure.core/key %) "+") (:tags msg)))))]
          (when (#{"JOIN" "PART"} (:command msg))
            (let [channels (str/split (message/param msg 0) #",")
                  _ (doseq [channel channels]
                      (when-not (message/valid-channel? channel) (throw (ex-info "Invalid channel" {}))))
                  desired (reduce (fn [m channel]
                                    (if (= "JOIN" (:command msg)) (assoc m (message/casefold channel) channel)
                                        (dissoc m (message/casefold channel)))) (:desired session) channels)]
              (when (> (count desired) (get-in runtime [:config :max-channels-per-network] 32))
                (throw (ex-info "Bouncer channel limit reached" {})))
              (swap! (:sessions runtime) assoc-in [key :desired] desired)))
          (when (#{"PRIVMSG" "NOTICE" "TAGMSG"} (:command msg))
            (swap! (:sessions runtime) update-in [key :pending]
                   #(vec (take-last 256 (conj % {:id (str (java.util.UUID/randomUUID)) :origin id :message msg})))))
          (client/send! upstream msg)
          (when (and (#{"PRIVMSG" "NOTICE" "TAGMSG"} (:command msg))
                     (not (contains? (:caps @(:state upstream)) "echo-message")))
            (upstream-message! runtime key upstream
                               (assoc msg :prefix {:nick (:nick session) :user "bouncer" :host "localhost"}))))
        (catch Exception _ (numeric! runtime id "263" (:command msg) "Cannot forward command"))))))

(defn- chathistory! [runtime id msg]
  (let [down (get @(:connections runtime) id) session (get @(:sessions runtime) (:session-key down))
        [subcommand target & selectors] (:params msg) target (or target "*")
        key (message/casefold target)]
    (cond
      (not (and ((:caps down) "batch") ((:caps down) "draft/chathistory")))
      (numeric! runtime id "421" "CHATHISTORY" "Capability not enabled")
      (and (message/valid-channel? target) (not (contains? (:channels session) key)))
      (numeric! runtime id "442" target "Not on channel")
      :else
      (try
        (let [limit (Long/parseLong (or (last selectors) ""))
              _ (when (> limit 100) (throw (ex-info "History response limit is 100" {})))
              entries (vec (filter #(= key (:target %)) (history/snapshot (:history session))))
              selected (history/select-history entries subcommand (vec (butlast selectors)) limit)
              batch (str "history-" (java.util.UUID/randomUUID))
              messages (mapv #(assoc-in (:message %) [:tags "batch"] batch) (:entries selected))]
          (doseq [message messages] (message/format (router/render message (:caps down))))
          (send-down! runtime id (server-msg runtime "BATCH" [(str "+" batch) "chathistory" target]))
          (doseq [message messages] (send-down! runtime id message))
          (send-down! runtime id (server-msg runtime "BATCH" [(str "-" batch)])))
        (catch Exception e
          (if (= ::message/invalid-message (:type (ex-data e)))
            (numeric! runtime id "417" "CHATHISTORY" "History response exceeds byte limit")
            (numeric! runtime id "461" "CHATHISTORY" "Invalid history request")))))))

(defn- downstream! [runtime peer]
  (let [id (:id peer) deadline (+ (System/nanoTime) (* 1000000 (get-in runtime [:config :registration-timeout-ms] 10000)))]
    (try
      (locking (:lock runtime)
        (swap! (:connections runtime) assoc id {:peer peer :caps #{} :cap? false :registered? false}))
      (loop []
        (let [registered? (get-in @(:connections runtime) [id :registered?])
              timeout (if registered? (get-in runtime [:config :read-timeout-ms] 180000)
                          (max 1 (quot (- deadline (System/nanoTime)) 1000000)))]
          (when (and (not registered?) (>= (System/nanoTime) deadline))
            (throw (ex-info "Bouncer registration deadline exceeded" {})))
          (.setSoTimeout ^Socket (:socket peer) (int timeout))
          (when-let [msg (transport/read-message! peer)]
            (when (:prefix msg) (throw (ex-info "Downstream supplied a prefix" {})))
            (locking (:lock runtime)
              (let [down (get @(:connections runtime) id)]
                (case (:command msg)
                  "CAP" (cap! runtime id msg)
                  "PASS" (authenticate! runtime id (message/param msg 0))
                  "USER" (if (:registered? down) (numeric! runtime id "462" "Already registered")
                             (if (and (= 4 (count (:params msg)))
                                      (re-matches #"[A-Za-z0-9._-]{1,16}" (message/param msg 0)))
                               (swap! (:connections runtime) assoc-in [id :user] (message/param msg 0))
                               (throw (ex-info "Invalid USER" {}))))
                  "NICK" (if-not (message/valid-nick? (message/param msg 0))
                           (numeric! runtime id "432" (message/param msg 0) "Invalid nickname")
                           (if (:registered? down) (forward! runtime id msg)
                               (swap! (:connections runtime) assoc-in [id :nick] (message/param msg 0))))
                  "PING" (send-down! runtime id (server-msg runtime "PONG" [(message/param msg 0)]))
                  "PONG" nil
                  "QUIT" (transport/close-peer! peer)
                  "CHATHISTORY" (if (:registered? down) (chathistory! runtime id msg) (numeric! runtime id "451" "Register first"))
                  (cond
                    (not (:registered? down)) (numeric! runtime id "451" "Register first")
                    (forwardable (:command msg)) (forward! runtime id msg)
                    :else (numeric! runtime id "421" (:command msg) "Unknown or unported command")))
                (when-not @(:closed? peer) (register! runtime id))))
            (when-not @(:closed? peer) (recur)))))
      (catch Exception _)
      (finally
        (transport/close-peer! peer)
        (locking (:lock runtime)
          (when-let [key (get-in @(:connections runtime) [id :session-key])]
            (swap! (:sessions runtime) update-in [key :downstreams] disj id))
          (swap! (:connections runtime) dissoc id))))))

(defn start! [options]
  (let [users (server/validate-accounts (:users options))
        _ (when (empty? users) (throw (ex-info "Bouncer needs users" {})))
        _ (when-not (or (:ssl-context options) (:allow-insecure-auth? options))
            (throw (ex-info "Bouncer authentication requires TLS or explicit :allow-insecure-auth?" {})))
        _ (doseq [[_ user] users]
            (when-not (and (<= 1 (count (:networks user)) 16)
                           (every? #(re-matches #"[A-Za-z0-9._-]{1,64}" %) (keys (:networks user))))
              (throw (ex-info "Each user needs named, privately owned networks" {})))
            (doseq [[_ network] (:networks user)] (client/validate-config network)))
        options (merge {:name "bouncer.local" :history-limit 500 :replay-limit 50 :max-clients 128} options {:users users})
        _ (when-not (and (<= 1 (:history-limit options) 10000) (<= 0 (:replay-limit options) 100)
                         (<= 1 (:max-channels-per-network options 32) 256)
                         (re-matches #"[A-Za-z0-9.-]{1,64}" (:name options)))
            (throw (ex-info "Invalid bouncer limits or name" {})))
        _ (doseq [[_ user] users [_ network] (:networks user)]
            (when (> (count (:channels network)) (:max-channels-per-network options 32))
              (throw (ex-info "Configured bouncer channels exceed limit" {}))))
        hash (:password-hash (first (vals users)))
        runtime {:config options :users users :sessions (atom {}) :connections (atom {}) :stopped? (atom false)
                 :lock (Object.) :dummy-password-hash (sasl/password-hash (str (java.util.UUID/randomUUID))
                                                                          (Long/parseLong (subs hash 4 6)))}
        listener (transport/listen! options #(downstream! runtime %))]
    (merge listener runtime)))

(defn upstream [bouncer account network]
  (get-in @(:sessions bouncer) [[(message/lower-case account) network] :client]))

(defn stop! [bouncer]
  (let [clients (locking (:lock bouncer)
                  (reset! (:stopped? bouncer) true)
                  (mapv :client (vals @(:sessions bouncer))))]
    (transport/stop! bouncer)
    (doseq [upstream clients] (client/close! upstream))
    (when-not (transport/wait-empty! bouncer 5000) (throw (ex-info "Bouncer sessions did not stop" {})))
    :stopped))
