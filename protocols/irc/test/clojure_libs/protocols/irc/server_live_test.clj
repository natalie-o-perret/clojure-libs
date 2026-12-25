(ns clojure-libs.protocols.irc.server-live-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net InetSocketAddress ServerSocket SocketException]
           [javax.net.ssl SNIHostName SSLSocket]))

(defn- live-client [srv nick caps & [options]]
  (let [c (client/start! (merge {:host "127.0.0.1" :port (:port srv) :nick nick :allow-insecure-auth? true
                                 :disable-default-caps? true :requested-caps caps} options))]
    (try (client/await-ready! c) (support/take-message! c #(#{"376" "422"} (:command %))) c
         (catch Exception e (client/close! c) (throw e)))))

(defn- raw-through [peer predicate]
  (loop [messages []]
    (let [msg (transport/read-message! peer)]
      (when-not msg (throw (ex-info "Unexpected peer EOF" {})))
      (let [messages (conj messages msg)] (if (predicate msg) messages (recur messages))))))

(defn- raw-register [srv nick caps]
  (let [peer (transport/connect! {:host "127.0.0.1" :port (:port srv) :read-timeout-ms 3000})]
    (try
      (doseq [msg (concat [(message/message "CAP" "LS" "302") (message/message "NICK" nick)
                           (message/message "USER" "u" "0" "*" nick)]
                          (when (seq caps) [(message/message "CAP" "REQ" (str/join " " caps))])
                          [(message/message "CAP" "END")])]
        (transport/send! peer msg))
      (raw-through peer #(#{"376" "422"} (:command %)))
      peer
      (catch Exception e (transport/close-peer! peer) (throw e)))))

(defn- barrier [c text]
  (client/send-command! c "PING" text)
  (support/messages-through! c #(and (= "PONG" (:command %)) (= text (message/trailing %)))))

(deftest actual-oper-queries-labels-notifications-and-kill
  (let [hash (sasl/password-hash "secret" 4)
        srv (server/start! {:allow-insecure-auth? true :opers {"root" {:password-hash hash}}})
        a (live-client srv "alice" ["message-tags" "server-time" "batch" "labeled-response" "echo-message" "away-notify" "setname"])
        b (live-client srv "bob" ["setname"])
        watcher (live-client srv "watcher" [])]
    (try
      (doseq [c [a b watcher]] (support/joined! c "#one"))
      (doseq [c [a b watcher]] (barrier c "initial"))
      (client/send-command! b "KILL" "alice" "denied")
      (support/take-message! b (support/command? "481"))
      (client/send-command! b "MODE" "bob" "+o")
      (support/take-message! b (support/command? "481"))
      (client/send-command! b "OPER" "root" "wrong")
      (support/take-message! b (support/command? "464"))
      (client/send-command! a "OPER" "root" "secret")
      (support/take-message! a (support/command? "381"))
      (client/send! a {:command "WHOIS" :params ["alice"] :tags {"label" "who"}})
      (let [start (support/take-message! a #(and (= "BATCH" (:command %)) (= "who" (get-in % [:tags "label"]))))
            batch (subs (message/param start 0) 1)
            replies (support/messages-through! a #(and (= "BATCH" (:command %)) (= (str "-" batch) (message/param % 0))))]
        (is (= "labeled-response" (message/param start 1)))
        (is (some (support/command? "313") replies))
        (is (some (support/command? "317") replies))
        (is (every? #(= batch (get-in % [:tags "batch"])) (butlast replies))))
      (client/send! a {:command "PRIVMSG" :params ["bob,watcher" "multi"] :tags {"label" "send"}})
      (doseq [c [b watcher]]
        (is (nil? (get-in (support/take-message! c (support/text? "multi")) [:tags "label"]))))
      (let [start (support/take-message! a #(and (= "BATCH" (:command %)) (= "send" (get-in % [:tags "label"]))))
            batch (subs (message/param start 0) 1)]
        (support/take-message! a #(and (= "BATCH" (:command %)) (= (str "-" batch) (message/param % 0)))))
      (client/send-command! b "MODE" "bob" "+w")
      (support/take-message! b (support/command? "MODE"))
      (client/send-command! a "WALLOPS" "operator broadcast")
      (support/take-message! a (support/command? "WALLOPS"))
      (support/take-message! b (support/command? "WALLOPS"))
      (is (not-any? (support/command? "WALLOPS") (barrier watcher "no-wallops")))
      (client/send-command! b "AWAY" "lunch")
      (is (= "lunch" (message/trailing (support/take-message! a (support/command? "AWAY")))))
      (client/send-command! a "SETNAME" "New Alice")
      (support/take-message! a (support/command? "SETNAME"))
      (is (= "New Alice" (message/trailing (support/take-message! b (support/command? "SETNAME")))))
      (is (not-any? #(#{"AWAY" "SETNAME"} (:command %)) (barrier watcher "no-cap-notifications")))
      (client/send! a {:command "PRIVMSG" :params ["watcher" (apply str (repeat 490 "x"))] :tags {"label" "too-long"}})
      (is (= "too-long" (get-in (support/take-message! a (support/command? "417")) [:tags "label"])))
      (is (not-any? (support/command? "PRIVMSG") (barrier watcher "still-alive")))
      (client/send-command! a "KILL" "bob" "test removal")
      (support/take-message! a #(and (= "QUIT" (:command %)) (= "bob" (get-in % [:prefix :nick]))))
      (is (= :stopped (deref (:done b) 3000 :timeout)))
      (client/send-command! a "WHOWAS" "bob")
      (is (= "bob" (message/param (support/take-message! a (support/command? "314")) 1)))
      (support/take-message! a (support/command? "369"))
      (client/send-command! a "JOIN" "0")
      (support/take-message! a (support/command? "PART"))
      (client/send-command! a "WHO" "watch*")
      (is (= "watcher" (message/param (support/take-message! a (support/command? "352")) 5)))
      (support/take-message! a (support/command? "315"))
      (doseq [[command code] [["ADMIN" "259"] ["INFO" "374"] ["LUSERS" "255"] ["USERHOST" "302"] ["STATS" "219"]]]
        (client/send-command! a command "watcher")
        (support/take-message! a (support/command? code)))
      (finally (doseq [c [a b watcher]] (client/close! c)) (server/stop! srv)))))

(deftest actual-post-registration-sasl-account-and-host-notifications
  (let [hash (sasl/password-hash "secret" 4)
        srv (server/start! {:allow-insecure-auth? true :accounts {"alice" {:name "Alice" :password-hash hash :host "alice.example"}}})
        modern (live-client srv "modern" ["account-tag" "account-notify" "chghost" "extended-join"])
        legacy (live-client srv "legacy" [])
        watcher (live-client srv "watcher" ["account-tag" "account-notify" "chghost" "extended-monitor"])
        actor (raw-register srv "actor" ["sasl" "account-tag" "account-notify" "chghost"])]
    (try
      (support/joined! modern "#one")
      (support/joined! legacy "#one")
      (transport/send! actor (message/message "JOIN" "#one"))
      (raw-through actor (support/command? "366"))
      (is (= ["#one" "*" "actor"] (:params (support/take-message! modern #(and (= "JOIN" (:command %)) (= "actor" (get-in % [:prefix :nick])))))))
      (support/take-message! legacy #(and (= "JOIN" (:command %)) (= "actor" (get-in % [:prefix :nick]))))
      (client/send-command! modern "MODE" "#one" "+v" "actor")
      (raw-through actor (support/command? "MODE"))
      (client/send-command! watcher "MONITOR" "+" "actor")
      (support/take-message! watcher (support/command? "730"))
      (transport/send! actor (message/message "AUTHENTICATE" "PLAIN"))
      (raw-through actor (support/command? "AUTHENTICATE"))
      (transport/send! actor (message/message "AUTHENTICATE" (sasl/encode (sasl/bytes "\u0000alice\u0000secret"))))
      (let [login (raw-through actor (support/command? "903"))]
        (is (= ["ACCOUNT" "CHGHOST" "900" "903"] (mapv :command login)))
        (is (= "actor!u@alice.example" (message/param (first (filter (support/command? "900") login)) 1))))
      (doseq [c [modern watcher]]
        (let [account (support/take-message! c (support/command? "ACCOUNT"))
              host (support/take-message! c (support/command? "CHGHOST"))]
          (is (= "Alice" (get-in account [:tags "account"])))
          (is (= ["Alice"] (:params account)))
          (is (= ["u" "alice.example"] (:params host)))
          (is (= "127.0.0.1" (get-in host [:prefix :host])))))
      (support/take-message! legacy (support/command? "QUIT"))
      (let [join (support/take-message! legacy (support/command? "JOIN"))
            restored (support/take-message! legacy #(and (= "MODE" (:command %)) (= "+v" (message/param % 1))))]
        (is (= ["#one"] (:params join)))
        (is (= "alice.example" (get-in join [:prefix :host])))
        (is (= "actor" (message/trailing restored))))
      (is (not-any? #(#{"ACCOUNT" "CHGHOST"} (:command %)) (barrier legacy "legacy-done")))
      (transport/send! actor (message/message "PRIVMSG" "modern" "authenticated"))
      (let [chat (support/take-message! modern (support/text? "authenticated"))]
        (is (= "Alice" (get-in chat [:tags "account"])))
        (is (= "alice.example" (get-in chat [:prefix :host]))))
      (transport/send! actor (message/message "AUTHENTICATE" "PLAIN"))
      (is (= "907" (:command (last (raw-through actor (support/command? "907"))))))
      (finally
        (transport/close-peer! actor)
        (doseq [c [modern legacy watcher]] (client/close! c))
        (server/stop! srv)))))

(deftest actual-dual-listener-sts-sni-and-tls-user-mode
  (let [dir (support/temp-dir)]
    (try
      (let [path (support/key-store! dir)
            context (transport/tls-context {:key-store path :key-password "changeit" :trust-store path :trust-password "changeit"})
            srv (server/start! {:port 0 :tls-port 0 :ssl-context context
                                :opers {"root" {:password-hash (sasl/password-hash "secret" 4)}}
                                :sts {:port 6697 :duration-seconds 3600 :preload? true :hostnames ["localhost"]}})
            plain (transport/connect! {:host "127.0.0.1" :port (:port srv) :read-timeout-ms 3000})
            socket ^SSLSocket (.createSocket (.getSocketFactory context) "localhost" (int (:tls-port srv)))
            secure (atom nil)]
        (try
          (transport/send! plain (message/message "CAP" "LS" "302"))
          (let [caps (raw-through plain #(and (= "CAP" (:command %)) (not= "*" (message/param % 2))))]
            (is (some #(str/includes? (message/trailing %) "sts=port=6697") caps)))
          (let [params (.getSSLParameters socket)]
            (.setEndpointIdentificationAlgorithm params "HTTPS")
            (.setServerNames params [(SNIHostName. "localhost")])
            (.setSSLParameters socket params))
          (.setSoTimeout socket 3000)
          (.startHandshake socket)
          (reset! secure (transport/peer socket {:read-timeout-ms 3000}))
          (transport/send! @secure (message/message "CAP" "LS" "302"))
          (let [caps (raw-through @secure #(and (= "CAP" (:command %)) (not= "*" (message/param % 2))))]
            (is (some #(str/includes? (message/trailing %) "sts=duration=3600,preload") caps)))
          (let [c (live-client {:port (:tls-port srv)} "tlsuser" [] {:host "localhost" :tls? true :ssl-context context})]
            (try
              (client/send-command! c "MODE" "tlsuser")
              (is (str/includes? (message/trailing (support/take-message! c (support/command? "221"))) "z"))
              (client/send-command! c "OPER" "root" "secret")
              (support/take-message! c (support/command? "381"))
              (finally (client/close! c))))
          (finally
            (transport/close-peer! plain)
            (if @secure (transport/close-peer! @secure) (.close socket))
            (server/stop! srv)))
        (is (.isClosed ^ServerSocket (:listener srv)))
        (is (.isClosed ^ServerSocket (get-in srv [:tls-listener :listener]))))
      (finally (support/delete-temp! dir)))))

(deftest actual-registration-order-keeps-authenticated-pending-nicks-private
  (let [hash (sasl/password-hash "secret" 4)
        srv (server/start! {:allow-insecure-auth? true :require-auth? true
                            :accounts {"alice" {:password-hash hash} "watcher" {:password-hash hash}}})
        watcher (live-client srv "watcher" [] {:sasl {:username "watcher" :password "secret"}})
        pending (transport/connect! {:host "127.0.0.1" :port (:port srv) :read-timeout-ms 3000})]
    (try
      (doseq [msg [(message/message "CAP" "LS" "302") (message/message "NICK" "alice")
                   (message/message "USER" "u" "0" "*" "Alice") (message/message "CAP" "REQ" "sasl")]]
        (transport/send! pending msg))
      (raw-through pending #(and (= "CAP" (:command %)) (= "ACK" (message/param % 1))))
      (client/send-command! watcher "MONITOR" "+" "alice")
      (is (= "alice" (message/trailing (support/take-message! watcher (support/command? "731")))))
      (client/send-command! watcher "NICK" "ALICE")
      (support/take-message! watcher (support/command? "433"))
      (client/send-command! watcher "PRIVMSG" "alice" "not delivered")
      (support/take-message! watcher (support/command? "401"))
      (transport/send! pending (message/message "PING" "pending"))
      (is (= ["PONG"] (mapv :command (raw-through pending (support/command? "PONG")))))
      (transport/send! pending (message/message "AUTHENTICATE" "PLAIN"))
      (raw-through pending (support/command? "AUTHENTICATE"))
      (transport/send! pending (message/message "AUTHENTICATE" (sasl/encode (sasl/bytes "\u0000alice\u0000secret"))))
      (is (= ["900" "903"] (mapv :command (raw-through pending (support/command? "903")))))
      (client/send-command! watcher "MONITOR" "S")
      (support/take-message! watcher (support/command? "731"))
      (client/send-command! watcher "PRIVMSG" "alice" "still pending")
      (support/take-message! watcher (support/command? "401"))
      (transport/send! pending (message/message "CAP" "END"))
      (is (= "001" (:command (first (raw-through pending (support/command? "376"))))))
      (is (str/starts-with? (message/trailing (support/take-message! watcher (support/command? "730"))) "alice!u@"))
      (client/send-command! watcher "PRIVMSG" "alice" "registered now")
      (is (= "registered now" (message/trailing (last (raw-through pending (support/command? "PRIVMSG"))))))
      (transport/send! pending (message/message "QUIT" "bye"))
      (support/take-message! watcher (support/command? "731"))
      (client/send-command! watcher "WHOWAS" "alice")
      (support/take-message! watcher (support/command? "314"))
      (finally (transport/close-peer! pending) (client/close! watcher) (server/stop! srv)))))

(deftest actual-kill-and-quit-deliver-final-error-before-eof
  (let [srv (server/start! {:allow-insecure-auth? true :opers {"root" {:password-hash (sasl/password-hash "secret" 4)}}})
        oper (live-client srv "oper" [])
        killed (raw-register srv "victim" [])
        quitting (raw-register srv "quitting" [])
        close! transport/close-peer! closed-under-lock (atom [])]
    (try
      (with-redefs [transport/close-peer! (fn [peer]
                                            (swap! closed-under-lock conj (Thread/holdsLock (:lock srv)))
                                            (close! peer))]
        (client/send-command! oper "OPER" "root" "secret")
        (support/take-message! oper (support/command? "381"))
        (client/send-command! oper "NOTICE" "victim" "before kill")
        (client/send-command! oper "KILL" "victim" "test removal")
        (let [messages (raw-through killed (support/command? "ERROR"))]
          (is (= ["NOTICE" "ERROR"] (mapv :command messages)))
          (is (= "before kill" (message/trailing (first messages))))
          (is (= "Killed by oper (test removal)" (message/trailing (last messages)))))
        (is (nil? (transport/read-message! killed)))
        (transport/send! quitting (message/message "QUIT" "self quit"))
        (is (= "self quit" (message/trailing (transport/read-message! quitting))))
        (is (nil? (transport/read-message! quitting)))
        (barrier oper "still responsive")
        (is (seq @closed-under-lock))
        (is (not-any? true? @closed-under-lock)))
      (finally
        (doseq [peer [killed quitting]] (transport/close-peer! peer))
        (client/close! oper)
        (server/stop! srv)))))

(deftest actual-ipv6-loopback-chat
  (if (try (with-open [socket (ServerSocket.)] (.bind socket (InetSocketAddress. "::1" 0)))
           true (catch SocketException _ false))
    (let [srv (server/start! {:bind "::1"})
          a (live-client srv "v6alice" [] {:host "::1"})
          b (live-client srv "v6bob" [] {:host "::1"})]
      (try
        (support/joined! a "#v6")
        (support/joined! b "#v6")
        (client/send-command! a "PRIVMSG" "#v6" "ipv6 chat")
        (let [msg (support/take-message! b (support/text? "ipv6 chat"))]
          (is (= "v6alice" (get-in msg [:prefix :nick])))
          (is (contains? #{"::1" "0:0:0:0:0:0:0:1"} (get-in msg [:prefix :host])))
          (is (= msg (message/parse (message/format msg)))))
        (finally (client/close! a) (client/close! b) (server/stop! srv))))
    (println "Skipping IPv6 loopback chat: ::1 is unavailable")))
