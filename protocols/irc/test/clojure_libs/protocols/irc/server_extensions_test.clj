(ns clojure-libs.protocols.irc.server-extensions-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.config :as config]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.router :as router]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.server.capabilities :as capabilities]
            [clojure-libs.protocols.irc.server.state :as state])
  (:import [java.time Instant]
           [javax.net.ssl SSLContext]))

(def now (Instant/parse "2026-12-25T12:00:00Z"))
(def password (delay (sasl/password-hash "secret" 4)))
(defn fresh
  ([] (fresh {}))
  ([options] (router/initial-state (merge {:now now :started-at (.minusSeconds now 45) :instance-id "test"} options))))
(defn registered [s id nick caps]
  (-> (router/add-client s id {:host "host.test"})
      (update-in [:clients id] assoc :nick nick :user "u" :realname (str "Real " nick) :registered? true :caps (set caps))))
(defn fire [s id command & params] (router/route s id (apply message/message command params)))
(defn messages [result id] (mapv second (filter #(= id (first %)) (:send result))))
(defn codes [result id] (mapv :command (messages result id)))
(defn joined [s id channel] (:state (fire s id "JOIN" channel)))

(deftest source-capabilities-and-atomic-cap-negotiation
  (let [s (router/add-client (fresh {:accounts {"alice" {:password-hash @password}} :allow-insecure-auth? true}) "a" {})
        ls (fire s "a" "CAP" "LS" "302")
        tokens (mapcat #(str/split (message/trailing %) #" ") (messages ls "a"))]
    (is (= (conj capabilities/supported "sasl=PLAIN") (set tokens)))
    (is (get-in ls [:state :clients "a" :cap?]))
    (is (contains? (get-in ls [:state :clients "a" :caps]) "cap-notify"))
    (let [nak (fire (:state ls) "a" "CAP" "REQ" "message-tags fake-cap")]
      (is (= "NAK" (message/param (first (messages nak "a")) 1)))
      (is (not (contains? (get-in nak [:state :clients "a" :caps]) "message-tags"))))
    (let [sticky (fire (:state ls) "a" "CAP" "REQ" "-cap-notify")]
      (is (contains? (get-in sticky [:state :clients "a" :caps]) "cap-notify"))))
  (let [s (router/add-client (fresh {}) "a" {})
        ls (fire s "a" "CAP" "LS")]
    (is (not (str/includes? (message/trailing (first (messages ls "a"))) "sasl")))))

(deftest sts-policy-and-completion-marker-capability-gates
  (let [s (-> (fresh {:sts {:port 6697 :duration-seconds 3600 :preload? true :hostnames ["irc.test"]}})
              (router/add-client "plain" {})
              (router/add-client "secure" {:tls? true :server-name "irc.test"})
              (router/add-client "other" {:tls? true :server-name "other.test"}))]
    (doseq [[id value] [["plain" "sts=port=6697"] ["secure" "sts=duration=3600,preload"]]]
      (let [ls (fire s id "CAP" "LS" "302")]
        (is (some #(str/includes? (message/trailing %) value) (messages ls id)))
        (let [nak (fire (:state ls) id "CAP" "REQ" "sts message-tags")]
          (is (= "NAK" (message/param (first (messages nak id)) 1)))
          (is (not (contains? (get-in nak [:state :clients id :caps]) "message-tags"))))))
    (is (not-any? #(str/includes? (message/trailing %) "sts=") (messages (fire s "other" "CAP" "LS" "302") "other")))
    (is (not-any? #(str/includes? (message/trailing %) "sts") (messages (fire s "plain" "CAP" "LS") "plain"))))
  (let [msg {:command "BATCH" :params ["+id" "chathistory"] :tags {"draft/chathistory-end" ""}}]
    (is (nil? (:tags (router/render msg #{"message-tags" "batch"}))))
    (is (= "" (get-in (router/render msg #{"draft/chathistory"}) [:tags "draft/chathistory-end"])))))

(deftest explicit-server-configuration-contract
  (let [ctx (SSLContext/getDefault)
        options {:allow-insecure-auth? true :opers {"Root" {:password-hash @password}}
                 :accounts {"alice" {:name "Alice" :password-hash @password :host "alice.example"}}}
        validated (server/validate-options options)]
    (is (= "Alice" (get-in validated [:accounts "alice" :name])))
    (is (= "alice.example" (get-in validated [:accounts "alice" :host])))
    (is (= @password (get-in validated [:opers "root" :password-hash])))
    (is (thrown? Exception (server/validate-options (dissoc options :allow-insecure-auth?))))
    (doseq [bad [(assoc options :allow-insecure-auth? "false")
                 (assoc options :accounts {"a" {:name "same" :password-hash @password} "b" {:name "SAME" :password-hash @password}})
                 (assoc options :accounts {"a" {:password-hash @password :host "bad\r\nhost"}})
                 (assoc options :opers {"root" {:password-hash @password :host "ignored"}})
                 {:tls-port 0} {:ssl-context ctx :sts {:port 6697 :duration-seconds 0 :preload? true :hostnames ["irc.test"]}}
                 {:ssl-context ctx :sts {:port 6697 :duration-seconds 3600 :hostnames []}}]]
      (is (thrown? Exception (server/validate-options bad))))
    (let [toml (str "[server]\nallow_insecure_auth=true\n[server.opers.root]\npassword_hash='" @password
                    "'\n[server.accounts.alice]\npassword_hash='" @password "'\nname='Alice'\nhost='alice.example'\n")]
      (is (= "Alice" (get-in (config/prepare (config/parse toml :toml)) [:server :accounts "alice" :name]))))
    (let [toml (str "[bouncer]\nallow_insecure_auth=true\n[bouncer.users.alice]\npassword_hash='" @password
                    "'\n[bouncer.users.alice.networks.local]\nauto_connect=true\nnick='alice'\n")]
      (is (true? (get-in (config/prepare (config/parse toml :toml)) [:bouncer :users "alice" :networks "local" :auto-connect?])))))
  (let [options {:offset 4294967296 :max-bytes 8589934592 :bind "127.0.0.1" :port 0 :advertise-address "127.0.0.1"}
        toml "[xdcc]\noffset=4294967296\nmax_bytes=8589934592\nbind='127.0.0.1'\nport=0\nadvertise_address='127.0.0.1'\n"]
    (is (= options (:xdcc (config/prepare {:xdcc options}))))
    (is (= options (:xdcc (config/prepare (config/parse toml :toml)))))))

(deftest user-modes-and-oper-permissions-cannot-be-self-granted
  (let [s (-> (fresh {:opers {"root" {:password-hash @password}} :allow-insecure-auth? true})
              (registered "a" "alice" []) (registered "b" "bob" []))]
    (doseq [[command params code] [["KILL" ["bob" "reason"] "481"] ["WALLOPS" ["text"] "481"]
                                   ["MODE" ["alice" "+o"] "481"] ["MODE" ["alice" "+r"] "501"]
                                   ["MODE" ["alice" "+z"] "501"] ["MODE" ["alice" "+?"] "501"]
                                   ["MODE" ["bob" "+i"] "502"] ["OPER" ["root" "wrong"] "464"]]]
      (let [r (apply fire s "a" command params)]
        (is (= [code] (codes r "a")))
        (is (not (get-in r [:state :clients "a" :oper?])))))
    (let [oper (fire s "a" "OPER" "root" "secret")
          s (:state oper)]
      (is (= ["381" "MODE"] (codes oper "a")))
      (is (get-in s [:clients "a" :oper?]))
      (is (contains? (get-in s [:clients "a" :user-modes]) \o))
      (is (= "221" (:command (first (messages (fire s "a" "MODE" "alice") "a")))))
      (let [deop (:state (fire s "a" "MODE" "alice" "-o"))]
        (is (not (get-in deop [:clients "a" :oper?])))
        (is (= ["481"] (codes (fire deop "a" "KILL" "bob" "reason") "a"))))
      (let [s (:state (fire s "b" "MODE" "bob" "+w"))
            r (fire s "a" "WALLOPS" "operator broadcast")]
        (is (= ["WALLOPS"] (codes r "a")))
        (is (= ["WALLOPS"] (codes r "b")))))))

(deftest administrative-query-numerics-and-who-visibility
  (let [s (-> (fresh) (registered "a" "alice" []) (registered "b" "bob" []) (router/add-client "pending" {})
              (assoc-in [:clients "pending" :nick] "reserved")
              (assoc-in [:clients "a" :oper?] true) (assoc-in [:clients "b" :away] "lunch"))]
    (doseq [[command expected] [["ADMIN" ["256" "257" "258" "259"]] ["INFO" ["371" "371" "374"]]
                                ["LUSERS" ["251" "254" "255"]] ["STATS" ["219"]] ["VERSION" ["351"]] ["TIME" ["391"]]]]
      (is (= expected (codes (fire s "a" command) "a"))))
    (is (= ["242" "219"] (codes (fire s "a" "STATS" "u") "a")))
    (is (str/includes? (message/trailing (first (messages (fire s "a" "STATS" "u") "a"))) "45 seconds"))
    (is (not (str/includes? (message/trailing (first (messages (fire s "a" "LUSERS") "a"))) "3 users")))
    (is (= "alice*=+u@host.test bob=-u@host.test" (message/trailing (first (messages (fire s "a" "USERHOST" "alice" "bob" "reserved") "a")))))
    (is (= ["352" "352" "315"] (codes (fire s "a" "WHO" "*") "a")))
    (is (= ["352" "315"] (codes (fire s "a" "WHO" "*" "o") "a")))
    (is (= "bob" (message/param (first (messages (fire s "a" "WHO" "b?b") "a")) 5)))
    (is (= ["401" "318"] (codes (fire s "a" "WHOIS" "reserved") "a")))
    (let [s (-> s (assoc-in [:clients "a" :oper?] false) (assoc-in [:clients "b" :user-modes] #{\i}))]
      (is (= ["352" "315"] (codes (fire s "a" "WHO" "0") "a")))
      (is (= ["352" "315"] (codes (fire s "a" "WHO" "bob") "a"))))))

(deftest channel-role-prefixes-no-implicit-names-and-join-zero
  (let [s (-> (fresh) (registered "a" "alice" ["extended-join" "no-implicit-names"])
              (registered "b" "bob" ["multi-prefix" "userhost-in-names"]))
        join-a (fire s "a" "JOIN" "#one")]
    (is (= ["JOIN" "331"] (codes join-a "a")))
    (is (= ["#one" "*" "Real alice"] (:params (first (messages join-a "a")))))
    (let [s (joined (:state join-a) "b" "#one")
          s (:state (fire s "a" "MODE" "#one" "+qaohv" "bob" "bob" "bob" "bob" "bob"))
          names (fire s "b" "NAMES" "#one")]
      (is (str/includes? (message/trailing (first (messages names "b"))) "~&@%+bob!u@host.test"))
      (is (not-any? #(= "MODE" (:command %)) (messages (fire s "a" "MODE" "#one" "+v" "bob") "a")))
      (is (= ["324" "329"] (codes (fire s "b" "MODE" "#one") "b")))
      (let [s (joined s "a" "#two") r (fire s "a" "JOIN" "0")]
        (is (= ["PART" "PART"] (codes r "a")))
        (is (empty? (get-in r [:state :clients "a" :channels])))
        (is (contains? (get-in r [:state :channels "#one" :members]) "b"))
        (is (nil? (get-in r [:state :channels "#two"])))))))

(deftest notifications-monitor-and-whowas-follow-registered-lifecycle
  (let [s (-> (fresh) (registered "a" "alice" ["setname"]) (registered "b" "bob" ["away-notify" "setname" "invite-notify"])
              (registered "w" "watcher" ["extended-monitor" "away-notify" "setname"]) (registered "legacy" "legacy" [])
              (joined "a" "#one") (joined "b" "#one") (joined "legacy" "#one") (joined "a" "#two") (joined "b" "#two"))
        monitor (fire s "w" "MONITOR" "+" "alice,newnick,missing")
        s (:state monitor)]
    (is (= ["730" "731"] (codes monitor "w")))
    (is (= ["732" "733"] (codes (fire s "w" "MONITOR" "L") "w")))
    (let [r (fire s "a" "AWAY" "gone")]
      (is (= ["306"] (codes r "a")))
      (is (= ["AWAY"] (codes r "b")))
      (is (= ["AWAY"] (codes r "w")))
      (is (= [] (codes r "legacy"))))
    (let [r (fire s "a" "SETNAME" "Changed Name")]
      (doseq [peer ["a" "b" "w"]] (is (= ["SETNAME"] (codes r peer))))
      (is (= [] (codes r "legacy"))))
    (let [invite (fire s "a" "INVITE" "watcher" "#one")]
      (is (= ["INVITE"] (codes invite "b")))
      (is (= ["INVITE"] (codes invite "w")))
      (is (= [] (codes invite "legacy"))))
    (let [r (fire s "a" "NICK" "newnick")]
      (is (= ["731" "730"] (codes r "w")))
      (is (= ["NICK"] (codes r "b")))
      (let [quit (router/disconnect (:state r) "a" "bye")]
        (is (= ["QUIT"] (codes quit "b")))
        (is (= ["731"] (codes quit "w")))
        (is (= ["314" "312" "369"] (codes (fire (:state quit) "b" "WHOWAS" "newnick") "b")))
        (is (= ["314" "312" "369"] (codes (fire (:state quit) "b" "WHOWAS" "alice") "b")))))
    (is (empty? (get-in (fire s "w" "MONITOR" "C") [:state :clients "w" :monitor])))))

(deftest monitor-bound-registration-and-kill-privacy
  (let [s (-> (fresh) (registered "w" "watcher" []) (router/add-client "a" {})
              (assoc-in [:clients "a" :nick] "alice"))
        monitored (:state (fire s "w" "MONITOR" "+" "alice"))]
    (is (= "alice" (message/trailing (first (messages (fire s "w" "MONITOR" "+" "alice") "w")))))
    (is (= [] (codes (fire monitored "a" "CAP" "LS" "302") "w")))
    (let [s (:state (fire monitored "a" "CAP" "LS" "302"))
          s (:state (fire s "a" "USER" "u" "0" "*" "Alice"))]
      (is (false? (get-in s [:clients "a" :registered?])))
      (is (= ["730"] (codes (fire s "a" "CAP" "END") "w"))))
    (let [s (assoc-in monitored [:clients "w" :oper?] true)]
      (is (= ["401"] (codes (fire s "w" "KILL" "alice" "not registered") "w")))
      (is (contains? (:clients s) "a"))))
  (let [s (registered (fresh) "w" "watcher" [])
        names (map #(str "nick" %) (range 101))
        result (reduce (fn [r chunk] (fire (:state r) "w" "MONITOR" "+" (str/join "," chunk)))
                       (state/result s []) (partition-all 20 names))]
    (is (= 100 (count (get-in result [:state :clients "w" :monitor]))))
    (is (some #{"734"} (codes result "w")))))

(deftest multi-target-messaging-private-history-and-completion
  (let [caps ["message-tags" "account-tag" "batch" "draft/chathistory"]
        s (-> (fresh) (registered "a" "alice" caps) (registered "b" "bob" caps) (registered "e" "eve" caps))
        s (assoc-in s [:clients "a" :account] "Alice")
        sent (fire s "a" "PRIVMSG" "bob,eve" "hello") s (:state sent)]
    (is (= ["PRIVMSG"] (codes sent "b")))
    (is (= ["PRIVMSG"] (codes sent "e")))
    (let [history (fire s "b" "CHATHISTORY" "LATEST" "alice" "*" "10")]
      (is (= ["BATCH" "PRIVMSG" "BATCH"] (codes history "b")))
      (is (= "" (get-in (first (messages history "b")) [:tags "draft/chathistory-end"])))
      (is (= "Alice" (get-in (second (messages history "b")) [:tags "account"]))))
    (let [s (:state (router/disconnect s "a" "bye"))
          s (-> s (registered "impostor" "alice" caps) (assoc-in [:clients "impostor" :account] "Mallory"))]
      (is (= "Alice" (get-in (second (messages (fire s "b" "CHATHISTORY" "LATEST" "alice" "*" "10") "b")) [:tags "account"])))
      (is (= ["BATCH" "BATCH"] (codes (fire s "impostor" "CHATHISTORY" "LATEST" "bob" "*" "10") "impostor"))))
    (let [target-result (fire s "b" "CHATHISTORY" "TARGETS" "timestamp=2026-12-25T11:00:00Z" "timestamp=2026-12-25T13:00:00Z" "10")]
      (is (= ["BATCH" "CHATHISTORY" "BATCH"] (codes target-result "b")))
      (is (= ["TARGETS" "alice"] (subvec (:params (second (messages target-result "b"))) 0 2))))
    (let [bad (fire s "b" "CHATHISTORY" "LATEST" "#private" "*" "10")]
      (is (= ["FAIL"] (codes bad "b")))
      (is (= ["CHATHISTORY" "INVALID_TARGET"] (subvec (:params (first (messages bad "b"))) 0 2))))))

(deftest labeled-responses-acks-batches-self-delivery-and-wire-rollback
  (let [s (-> (fresh) (registered "a" "alice" ["labeled-response" "batch" "echo-message" "message-tags"])
              (registered "b" "bob" ["message-tags"]))
        labeled #(router/route s "a" (assoc % :tags {"label" "request"}))]
    (is (= "request" (get-in (first (messages (labeled (message/message "PRIVMSG" "missing" "hello")) "a")) [:tags "label"])))
    (is (= ["ACK"] (codes (labeled (message/message "PONG" "token")) "a")))
    (let [r (labeled (message/message "WHOIS" "alice"))]
      (is (= "labeled-response" (message/param (first (messages r "a")) 1)))
      (is (= "request" (get-in (first (messages r "a")) [:tags "label"])))
      (is (every? #(contains? (:tags %) "batch") (butlast (rest (messages r "a"))))))
    (let [r (labeled (message/message "PRIVMSG" "alice" "self"))]
      (is (= ["PRIVMSG" "PRIVMSG"] (codes r "a")))
      (is (nil? (get-in (first (messages r "a")) [:tags "label"])))
      (is (= "request" (get-in (second (messages r "a")) [:tags "label"]))))
    (is (nil? (get-in (first (messages (labeled (message/message "PRIVMSG" "bob" "private")) "b")) [:tags "label"])))
    (let [r (labeled (message/message "PRIVMSG" "bob" (apply str (repeat 490 "x"))))]
      (is (= ["417"] (codes r "a")))
      (is (= s (:state r)))
      (is (empty? (messages r "b"))))
    (let [r (router/route s "a" {:command "PRIVMSG" :params ["bob" "hello"] :tags {"+huge" (apply str (repeat 4088 "x"))}})]
      (is (= ["417"] (codes r "a")))
      (is (= s (:state r))))))

(deftest case-equivalent-message-targets-deliver-and-store-once
  (let [s (-> (fresh) (registered "a" "alice" ["message-tags"]) (registered "b" "bob" ["message-tags"])
              (joined "a" "#room") (joined "b" "#room"))]
    (doseq [command ["PRIVMSG" "NOTICE" "TAGMSG"] target ["bob,BOB" "#room,#ROOM"]]
      (let [r (apply fire s "a" command (cond-> [target] (not= "TAGMSG" command) (conj "once")))
            path (if (str/starts-with? target "#") [:channels "#room" :history] [:clients "b" :private-history "alice"])]
        (is (= [command] (codes r "b")))
        (is (= (if (= "TAGMSG" command) 0 1) (count (get-in r (into [:state] path)))))
        (is (= 1 (get-in r [:state :sequence])))
        (when (and (not (str/starts-with? target "#")) (not= "TAGMSG" command))
          (is (= 1 (count (get-in r [:state :clients "a" :private-history "bob"])))))))
    (let [r (fire s "a" "PRIVMSG" "Missing,MISSING" "none")]
      (is (= ["401"] (codes r "a")))
      (is (= "Missing" (message/param (first (messages r "a")) 1))))
    (let [targets (map #(str "n" %) (range 32))
          r (fire s "a" "PRIVMSG" (str/join "," (mapcat #(vector % (message/upper-case %)) targets)) "none")]
      (is (= (vec (repeat 32 "401")) (codes r "a"))))
    (let [r (fire s "a" "PRIVMSG" (str/join "," (map #(str "n" %) (range 33))) "none")]
      (is (= ["407"] (codes r "a")))
      (is (= s (:state r))))))

(deftest source-sasl-registration-order-abort-and-mechanism-numerics
  (let [s (-> (fresh {:accounts {"alice" {:password-hash @password}} :require-auth? true :allow-insecure-auth? true})
              (registered "w" "watcher" []) (router/add-client "a" {})
              (assoc-in [:clients "a" :caps] #{"sasl"}) (assoc-in [:clients "a" :cap?] true))
        s (:state (fire s "w" "MONITOR" "+" "alice"))]
    (is (= ["908" "904"] (codes (fire s "a" "AUTHENTICATE" "SCRAM-SHA-256") "a")))
    (let [s (:state (fire s "a" "AUTHENTICATE" "PLAIN"))
          login (fire s "a" "AUTHENTICATE" (sasl/encode (sasl/bytes "\u0000alice\u0000secret")))
          s (:state login)]
      (is (= ["900" "903"] (codes login "a")))
      (is (false? (get-in s [:clients "a" :registered?])))
      (is (empty? (messages login "w")))
      (let [s (:state (fire s "a" "NICK" "alice"))
            s (:state (fire s "a" "USER" "u" "0" "*" "Alice"))
            end (fire s "a" "CAP" "END")]
        (is (true? (get-in end [:state :clients "a" :registered?])))
        (is (= ["730"] (codes end "w")))))
    (let [s (:state (fire s "a" "NICK" "alice"))
          s (:state (fire s "a" "USER" "u" "0" "*" "Alice"))
          s (:state (fire s "a" "AUTHENTICATE" "PLAIN"))
          aborted (fire s "a" "CAP" "END")]
      (is (= ["906" "464"] (codes aborted "a")))
      (is (= #{"a"} (:close aborted)))
      (is (not (contains? (get-in aborted [:state :clients "a"]) :sasl-buffer)))
      (is (nil? (get-in aborted [:state :clients "a" :account]))))
    (let [s (:state (fire s "a" "AUTHENTICATE" "PLAIN"))]
      (is (= ["905"] (codes (fire s "a" "AUTHENTICATE" (apply str (repeat 401 "x"))) "a"))))))

(deftest labeled-history-and-self-messages-without-echo
  (let [caps ["batch" "draft/chathistory" "labeled-response" "account-tag"]
        s (-> (fresh) (registered "a" "alice" caps) (registered "b" "bob" caps))
        s (:state (fire s "a" "PRIVMSG" "bob" "stored"))
        history (router/route s "b" {:command "CHATHISTORY" :params ["LATEST" "alice" "*" "10"] :tags {"label" "history"}})]
    (is (= ["BATCH" "PRIVMSG" "BATCH"] (codes history "b")))
    (is (= "history" (get-in (first (messages history "b")) [:tags "label"])))
    (is (= "chathistory" (message/param (first (messages history "b")) 1)))
    (let [self (router/route s "a" {:command "PRIVMSG" :params ["alice" "self"] :tags {"label" "self"}})]
      (is (= ["PRIVMSG" "ACK"] (codes self "a")))
      (is (nil? (get-in (first (messages self "a")) [:tags "label"])))
      (is (= "self" (get-in (second (messages self "a")) [:tags "label"]))))))

(deftest history-time-references-match-wire-precision-and-identity
  (let [caps ["batch" "draft/chathistory" "account-tag"]
        s (-> (fresh {:now (.plusNanos now 123456789)}) (registered "a" "alice" caps) (registered "b" "bob" caps))
        sent (fire s "a" "PRIVMSG" "bob" "before-auth") s (:state sent)
        timestamp (get-in s [:clients "b" :private-history "alice" 0 :message :tags "time"])]
    (is (= "2026-12-25T12:00:00.123Z" timestamp))
    (is (= ["BATCH" "BATCH"] (codes (fire s "b" "CHATHISTORY" "AFTER" "alice" (str "timestamp=" timestamp) "10") "b")))
    (let [s (assoc-in s [:clients "a" :account] "Alice")
          replay (second (messages (fire s "b" "CHATHISTORY" "LATEST" "alice" "*" "10") "b"))]
      (is (nil? (get-in replay [:tags "account"]))))))

(deftest names-and-private-history-stay-bounded
  (let [s (-> (fresh) (registered "a" "alice" ["userhost-in-names" "multi-prefix"]) (joined "a" "#one"))
        s (reduce (fn [s n]
                    (-> s (registered (str n) (str "nick" n) [])
                        (assoc-in [:clients (str n) :host] (str (apply str (repeat 240 "a")) ".example"))
                        (joined (str n) "#one"))) s (range 20))
        r (fire s "a" "NAMES" "#one")]
    (is (> (count (codes r "a")) 10))
    (is (every? #(<= (message/utf8-size (message/format %)) 4606) (messages r "a"))))
  (let [s (-> (fresh) (registered "a" "alice" []) (registered "b" "nick0" []))
        s (reduce (fn [s n]
                    (let [name (str "nick" n) s (:state (fire s "b" "NICK" name))]
                      (:state (fire s "a" "PRIVMSG" name "bounded")))) s (range 140))]
    (is (= 128 (count (get-in s [:clients "a" :private-history]))))
    (is (= 1 (count (get-in s [:clients "b" :private-history]))))))
