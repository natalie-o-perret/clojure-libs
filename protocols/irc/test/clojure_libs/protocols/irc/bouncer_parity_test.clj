(ns clojure-libs.protocols.irc.bouncer-parity-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.bouncer :as bouncer]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport]))

(defn- fake-network []
  (let [accepted (atom []) events (atom [])
        listener
        (transport/listen!
         {}
         (fn [peer]
           (let [nick (atom "*") caps (atom #{})
                 send! #(transport/send! peer {:prefix {:nick "upstream.test"} :command %1 :params (vec %2)})]
             (swap! accepted conj peer)
             (loop []
               (when-let [msg (transport/read-message! peer)]
                 (swap! events conj msg)
                 (case (:command msg)
                   "NICK" (reset! nick (message/param msg 0))
                   "CAP" (case (message/param msg 0)
                           "LS" (send! "CAP" [@nick "LS" (str/join " " (sort bouncer/capabilities))])
                           "REQ" (do (reset! caps (set (str/split (message/param msg 1) #" +")))
                                     (send! "CAP" [@nick "ACK" (message/param msg 1)]))
                           "END" (do (send! "001" [@nick "Welcome"])
                                     (send! "376" [@nick "End of MOTD"]))
                           nil)
                   "JOIN" (when-not (= "0" (message/param msg 0))
                            (transport/send! peer {:prefix {:nick @nick :user "user" :host "localhost"}
                                                   :command "JOIN"
                                                   :params (cond-> [(message/param msg 0)]
                                                             (@caps "extended-join") (into ["account" "Real name"]))}))
                   "LUSERS" (send! "251" [@nick "There are two users"])
                   "PING" (send! "PONG" (:params msg))
                   nil)
                 (recur))))))]
    (assoc listener :accepted accepted :events events)))

(defn- running-bouncer [network & [options]]
  (bouncer/start! {:allow-insecure-auth? true
                   :users {"alice" {:password-hash (sasl/password-hash "secret" 4)
                                    :networks {"net" (merge {:port (:port network) :nick "upstreamNick"
                                                             :reconnect-delay-ms 20} options)}}}}))

(defn- attach! [bnc options]
  (let [c (client/start! (merge {:port (:port bnc) :nick "device" :password "alice/net:secret"
                                 :allow-insecure-auth? true} options))]
    (try (client/await-ready! c) c (catch Exception e (client/close! c) (throw e)))))

(defn- barrier! [c]
  (let [token (str (random-uuid))]
    (client/send-command! c "PING" token)
    (support/messages-through! c #(and (= "PONG" (:command %)) (= token (message/trailing %))))))

(defn- upstream-ready! [bnc]
  (is (support/eventually #(some-> (bouncer/upstream bnc "alice" "net") :state deref :status (= :registered))))
  (let [c (bouncer/upstream bnc "alice" "net")]
    (barrier! c)
    c))

(deftest eager-connect-rejoin-keys-and-transparent-queries
  (let [network (fake-network) bnc (running-bouncer network {:auto-connect? true}) clients (atom [])]
    (try
      (let [upstream (upstream-ready! bnc)]
        (is (empty? @(:connections bnc)))
        (is (true? (get-in upstream [:config :disable-default-caps?])))
        (is (= (disj bouncer/capabilities "draft/chathistory")
               (set (get-in upstream [:config :requested-caps]))))
        (let [c (attach! bnc {})]
          (swap! clients conj c)
          (barrier! c)
          (client/send-command! c "JOIN" "#locked" "channel-secret")
          (support/take-message! c #(and (= "JOIN" (:command %)) (= "#locked" (message/param % 0))))
          (is (= {:name "#locked" :key "channel-secret"}
                 (get-in @(:sessions bnc) [["alice" "net"] :desired "#locked"])))
          (let [count-before (count @(:accepted network))]
            (transport/close-peer! (:peer @(:state upstream)))
            (is (support/eventually #(> (count @(:accepted network)) count-before)))
            (is (support/eventually #(>= (count (filter (fn [m] (and (= "JOIN" (:command m))
                                                                     (= ["#locked" "channel-secret"] (:params m))))
                                                        @(:events network))) 2))))
          (upstream-ready! bnc)
          (client/send-command! c "LUSERS")
          (is (= "There are two users" (message/trailing (support/take-message! c (support/command? "251")))))
          (client/send-command! c "JOIN" "0")
          (is (support/eventually #(empty? (get-in @(:sessions bnc) [["alice" "net"] :desired]))))
          (client/send-command! c "AUTHENTICATE" "+")
          (support/take-message! c (support/command? "462"))
          (is (not-any? (support/command? "AUTHENTICATE") @(:events network)))))
      (finally (doseq [c @clients] (client/close! c)) (bouncer/stop! bnc) (transport/stop! network)))))

(deftest notifications-and-extended-join-are-rendered-per-downstream
  (let [network (fake-network) bnc (running-bouncer network {:auto-connect? true :channels ["#room"]})
        clients (atom [])]
    (try
      (let [upstream (upstream-ready! bnc)
            modern (attach! bnc {:requested-caps (vec (sort bouncer/capabilities))})
            legacy (attach! bnc {:disable-default-caps? true})
            peer (last @(:accepted network))
            prefix {:nick "speaker" :user "user" :host "localhost"}]
        (swap! clients into [modern legacy])
        (barrier! modern)
        (barrier! legacy)
        (doseq [[command params] [["AWAY" ["Away"]] ["ACCOUNT" ["account"]]
                                  ["CHGHOST" ["newuser" "newhost"]] ["SETNAME" ["New name"]]
                                  ["JOIN" ["#room" "account" "Speaker name"]]
                                  ["INVITE" ["someoneElse" "#room"]]
                                  ["BATCH" ["+upstream-batch" "chathistory" "#room"]]]]
          (transport/send! peer {:prefix prefix :command command :params params}))
        (transport/send! peer {:prefix prefix :command "PRIVMSG" :params ["#room" "batched message"]
                               :tags {"batch" "upstream-batch" "account" "account"}})
        (transport/send! peer {:prefix prefix :command "BATCH" :params ["-upstream-batch"]})
        (barrier! upstream)
        (let [modern-messages (barrier! modern) legacy-messages (barrier! legacy)]
          (doseq [command ["AWAY" "ACCOUNT" "CHGHOST" "SETNAME" "INVITE"]]
            (is (= 1 (count (filter (support/command? command) modern-messages))))
            (is (not-any? (support/command? command) legacy-messages)))
          (is (= 2 (count (filter (support/command? "BATCH") modern-messages))))
          (is (not-any? (support/command? "BATCH") legacy-messages))
          (is (= ["#room" "account" "Speaker name"] (:params (first (filter (support/command? "JOIN") modern-messages)))))
          (is (= ["#room"] (:params (first (filter (support/command? "JOIN") legacy-messages)))))
          (is (= "upstream-batch" (get-in (first (filter (support/text? "batched message") modern-messages)) [:tags "batch"])))
          (is (nil? (:tags (first (filter (support/text? "batched message") legacy-messages))))))
        (client/send-command! legacy "CAP" "LIST")
        (is (str/includes? (message/trailing (support/take-message! legacy (support/command? "CAP"))) "cap-notify")))
      (finally (doseq [c @clients] (client/close! c)) (bouncer/stop! bnc) (transport/stop! network)))))

(deftest chathistory-targets-uses-owned-history-with-exclusive-bounds
  (let [network (fake-network) bnc (running-bouncer network {:auto-connect? true :channels ["#room"]})
        clients (atom [])]
    (try
      (let [upstream (upstream-ready! bnc)
            c (attach! bnc {:disable-default-caps? true :requested-caps ["batch" "draft/chathistory"]})
            peer (last @(:accepted network))]
        (swap! clients conj c)
        (barrier! c)
        (doseq [[nick target timestamp] [["boundary" "upstreamNick" "2026-01-01T00:00:00Z"]
                                         ["one" "upstreamNick" "2026-01-01T01:00:00Z"]
                                         ["speaker" "#room" "2026-01-01T02:00:00Z"]
                                         ["two" "upstreamNick" "2026-01-01T03:00:00Z"]]]
          (transport/send! peer {:prefix {:nick nick :user "user" :host "localhost"}
                                 :command "PRIVMSG" :params [target "history"] :tags {"time" timestamp}}))
        (barrier! upstream)
        (barrier! c)
        (doseq [[limit targets complete?] [["2" ["two" "#room"] false] ["100" ["two" "#room" "one"] true]]]
          (client/send-command! c "CHATHISTORY" "TARGETS" "timestamp=2026-01-01T00:00:00Z"
                                "timestamp=2026-01-02T00:00:00Z" limit)
          (let [start (support/take-message! c (support/command? "BATCH")) batch (subs (message/param start 0) 1)
                replies (support/messages-through! c #(and (= "BATCH" (:command %)) (= (str "-" batch) (message/param % 0))))]
            (is (= "draft/chathistory-targets" (message/param start 1)))
            (is (= complete? (contains? (:tags start) "draft/chathistory-end")))
            (is (= targets (mapv #(message/param % 1) (filter (support/command? "CHATHISTORY") replies))))))
        (client/send-command! c "CHATHISTORY" "TARGETS" "msgid=invalid" "timestamp=2026-01-02T00:00:00Z" "10")
        (support/take-message! c (support/command? "461")))
      (finally (doseq [c @clients] (client/close! c)) (bouncer/stop! bnc) (transport/stop! network)))))

(deftest replay-state-retains-roles-and-self-notifications
  (let [session {:nick "self" :prefix {:nick "self" :user "old" :host "oldhost"}
                 :channels {"#room" {:names #{"speaker"}}}}
        roles (#'bouncer/track-channel session {:command "MODE" :params ["#room" "+qaohv" "speaker" "speaker" "speaker" "speaker" "speaker"]})
        renamed (#'bouncer/track-channel roles {:prefix {:nick "speaker"} :command "NICK" :params ["renamed"]})]
    (is (= #{"~&@%+speaker"} (get-in roles [:channels "#room" :names])))
    (is (= #{"~&@%+renamed"} (get-in renamed [:channels "#room" :names])))
    (is (= "newuser" (get-in (#'bouncer/track-channel session {:prefix {:nick "self"} :command "CHGHOST"
                                                               :params ["newuser" "newhost"]}) [:prefix :user])))
    (is (= "account" (:account (#'bouncer/track-channel session {:prefix {:nick "self"} :command "ACCOUNT" :params ["account"]}))))
    (is (= "New name" (:realname (#'bouncer/track-channel session {:prefix {:nick "self"} :command "SETNAME" :params ["New name"]}))))))

(deftest eager-startup-failure-closes-the-listener
  (let [listen! transport/listen! listener (atom nil)]
    (with-redefs [transport/listen! (fn [options handle]
                                      (let [running (listen! options handle)] (reset! listener running) running))
                  client/start! (fn [_] (throw (ex-info "Injected upstream startup failure" {})))]
      (is (thrown-with-msg? Exception #"Injected upstream startup failure"
                            (bouncer/start! {:allow-insecure-auth? true
                                             :users {"alice" {:password-hash (sasl/password-hash "secret" 4)
                                                              :networks {"net" {:nick "upstreamNick" :auto-connect? true}}}}}))))
    (is (.isClosed ^java.net.ServerSocket (:listener @listener)))
    (is (false? @(:running? @listener)))))

(deftest cap-requests-pause-registration-without-an-initial-ls
  (let [runtime {:connections (atom {"pending" {:nick "*" :caps #{} :registered? false}})}
        sent (atom [])]
    (with-redefs [transport/send! (fn [_ msg] (swap! sent conj msg))]
      (#'bouncer/cap! runtime "pending" (message/message "CAP" "req" "extended-join"))
      (is (true? (get-in @(:connections runtime) ["pending" :cap?])))
      (is (contains? (get-in @(:connections runtime) ["pending" :caps]) "extended-join"))
      (is (= "ACK" (message/param (last @sent) 1)))
      (#'bouncer/cap! runtime "pending" (message/message "CAP" "ls" "302"))
      (#'bouncer/cap! runtime "pending" (message/message "CAP" "LS" "301"))
      (#'bouncer/cap! runtime "pending" (message/message "CAP" "REQ" "-cap-notify"))
      (is (contains? (get-in @(:connections runtime) ["pending" :caps]) "cap-notify"))
      (#'bouncer/cap! runtime "pending" (message/message "CAP" "end"))
      (is (false? (get-in @(:connections runtime) ["pending" :cap?]))))))
