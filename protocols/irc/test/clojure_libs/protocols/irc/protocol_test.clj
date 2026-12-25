(ns clojure-libs.protocols.irc.protocol-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure-libs.protocols.irc.config :as config]
            [clojure-libs.protocols.irc.history :as history]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.mode :as mode]
            [clojure-libs.protocols.irc.router :as router]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.transport :as transport]
            [clojure-libs.protocols.irc.xdcc :as xdcc])
  (:import [java.io ByteArrayInputStream EOFException]
           [java.time Instant]
           [java.util Locale]))

(deftest source-message-regressions
  (doseq [[raw command params prefix]
          [["PING :irc.example.com" "PING" ["irc.example.com"] nil]
           [":nick!user@host PRIVMSG #channel :hello world" "PRIVMSG" ["#channel" "hello world"] {:nick "nick" :user "user" :host "host"}]
           [":irc.example.com 001 nick :Welcome to the IRC network, nick!" "001" ["nick" "Welcome to the IRC network, nick!"] {:nick "irc.example.com"}]
           ["CAP * LS :sasl multi-prefix" "CAP" ["*" "LS" "sasl multi-prefix"] nil]
           ["privmsg nick :" "PRIVMSG" ["nick" ""] nil]]]
    (let [parsed (message/parse raw)]
      (is (= command (:command parsed)))
      (is (= params (:params parsed)))
      (is (= prefix (:prefix parsed)))
      (is (= parsed (message/parse (message/format parsed))))))
  (is (= "semi;space back\\slash\r\nunknownqtrailing"
         (get-in (message/parse "@tag=semi\\:space\\sback\\\\slash\\r\\nunknown\\qtrailing\\ PRIVMSG nick :hi") [:tags "tag"])))
  (is (str/starts-with? (message/format {:tags {"+reply" "parent" "msgid" "child"}
                                         :command "PRIVMSG" :params ["nick" "hi"]}) "@msgid=child;+reply=parent "))
  (is (= {:nick "nick" :user "user"} (message/parse-prefix "nick!user")))
  (is (= "nick!user" (message/format-prefix {:nick "nick" :user "user"})))
  (is (= "nick@host" (message/format-prefix {:nick "nick" :host "host"})))
  (is (= "nick" (message/param {:params ["nick"]} 0)))
  (is (= "" (message/param {} -1)))
  (is (= "a{}|~" (message/casefold "A[]\\^"))))

(deftest byte-limits-and-injection
  (is (not (message/input-too-long? (str "@" (apply str (repeat 4094 "a")) " PING x"))))
  (is (message/input-too-long? (str "@" (apply str (repeat 4095 "a")) " PING x")))
  (is (not (message/input-too-long? (apply str (repeat 255 "é")))))
  (is (message/input-too-long? (apply str (repeat 256 "é"))))
  (doseq [raw ["" " " ":prefix" "@tag" "@bad/key/name=x PING" "@;x PING" "@=x PING"
               "PING\r\nQUIT" "PING\n\n" "PING :a\u0000b" ": PING" "@t :s" "CMD1 x"
               (str "CMD " (str/join " " (repeat 16 "x")))]]
    (is (thrown? clojure.lang.ExceptionInfo (message/parse raw)) raw))
  (doseq [msg [{:command "PRIVMSG" :params ["nick" "hi\r\nOPER admin"]}
               {:command "PING\nQUIT"}
               {:command "PRIVMSG" :params ["two targets" "hi"]}
               {:command "PING" :prefix {:nick "fake server"}}
               {:command "PING" :tags {"x\r\n" "v"}}
               {:command "PING" :params [42]}]]
    (is (thrown? clojure.lang.ExceptionInfo (message/format msg))))
  (doseq [value ["" "a;b c\\d\r\ne" "é😀" "\\" "unknownq"]]
    (let [m {:command "PRIVMSG" :params ["nick" "hello"] :tags {"test" value}}]
      (is (= m (message/parse (message/format m)))))))

(deftest ipv6-prefixes-only-allow-colons-in-the-host
  (doseq [[wire prefix] [["nick!user@::1" {:nick "nick" :user "user" :host "::1"}]
                         ["nick@2001:db8::1" {:nick "nick" :host "2001:db8::1"}]
                         ["nick!user@::ffff:192.0.2.1" {:nick "nick" :user "user" :host "::ffff:192.0.2.1"}]]]
    (is (= prefix (message/parse-prefix wire)))
    (is (= wire (message/format-prefix prefix)))
    (let [msg {:prefix prefix :command "PRIVMSG" :params ["#v6" "hello"]}]
      (is (= msg (message/parse (message/format msg))))))
  (doseq [wire [nil "" ":nick" "ni:ck" "nick!us:er" "ni:ck!user@::1" "nick!us:er@::1"
                "@::1" "nick!user@" "nick!user@::1 other" "nick!user@::1\r\nQUIT" "nick!user@::1\u0000"]]
    (is (thrown? clojure.lang.ExceptionInfo (message/parse-prefix wire)) (pr-str wire)))
  (doseq [prefix [{:nick "ni:ck" :host "::1"} {:nick "nick" :user "us:er" :host "::1"}
                  {:nick "nick@::1"} {:nick "nick" :user "user@::1"}]]
    (is (thrown? clojure.lang.ExceptionInfo (message/format-prefix prefix)))))

(deftest unicode-and-locale-boundaries
  (is (thrown? java.nio.charset.CharacterCodingException (message/utf8-size (str (char 0xd800)))))
  (let [original (Locale/getDefault)]
    (try
      (Locale/setDefault (Locale/forLanguageTag "tr"))
      (is (= "PRIVMSG" (:command (message/parse "privmsg nick :hi"))))
      (is (= "PLAIN" (:name (sasl/mechanism {:mechanism "plain" :username "user" :password "pass"}))))
      (is (= "i{}|~Ä" (message/casefold "I[]\\^Ä")))
      (Locale/setDefault (Locale/forLanguageTag "de"))
      (is (= "45.6M" (xdcc/format-size 47815065)))
      (finally (Locale/setDefault original)))))

(deftest bounded-strict-reader
  (is (= "PING x" (transport/read-line! (ByteArrayInputStream. (sasl/bytes "PING x\r\n")))))
  (is (nil? (transport/read-line! (ByteArrayInputStream. (byte-array 0)))))
  (doseq [text ["PING x\n" "PING\rX\r\n" "P\u0000ING\r\n" (apply str (repeat 4608 "a"))]]
    (is (thrown? clojure.lang.ExceptionInfo (transport/read-line! (ByteArrayInputStream. (sasl/bytes text))))))
  (is (thrown? EOFException (transport/read-line! (ByteArrayInputStream. (sasl/bytes "PING")))))
  (is (thrown? java.nio.charset.CharacterCodingException
               (transport/read-line! (ByteArrayInputStream. (byte-array [(unchecked-byte 0xc3) 40 13 10]))))))

(deftest modes
  (let [changes [{:add? true :mode \o :arg "nick"} {:add? false :mode \v :arg "other"}
                 {:add? true :mode \b :arg "*!*@*"}]]
    (is (= changes (mode/parse "+o-v+b" ["nick" "other" "*!*@*"])))
    (is (= ["+o-v+b" ["nick" "other" "*!*@*"]] (mode/format-changes changes))))
  (is (= [{:add? false :mode \l} {:add? true :mode \l :arg "20"}] (mode/parse "-l+l" ["20"])))
  (is (= ["" []] (mode/format-changes [])))
  (let [types {\m :flag \k :argument \b :list}
        m (reduce #(mode/apply-change %1 %2 types) mode/empty-set
                  [{:mode \m :add? true} {:mode \k :add? true :arg "key"}
                   {:mode \b :add? true :arg "mask"} {:mode \b :add? true :arg "mask"}])]
    (is (= "+mk key" (mode/format-set m)))
    (is (= #{"mask"} (get-in m [:lists \b])))
    (is (= #{} (get-in (mode/apply-change m {:mode \b :add? false :arg "mask"} types) [:lists \b])))
    (is (thrown? clojure.lang.ExceptionInfo (mode/apply-change m {:mode \x :add? true} types)))
    (is (thrown? clojure.lang.ExceptionInfo (mode/apply-change m {:mode \k :add? true} types)))))

(deftest history-selectors
  (let [base (Instant/parse "2026-09-08T12:00:00Z")
        entries (mapv (fn [i id] {:time (.plusSeconds base i) :message {:tags {"msgid" id}}}) (range 5) ["a" "b" "c" "d" "e"])]
    (doseq [[command selectors limit ids complete?]
            [["LATEST" ["*"] 2 ["d" "e"] false]
             ["BEFORE" ["msgid=d"] 2 ["b" "c"] false]
             ["AFTER" ["msgid=b"] 2 ["c" "d"] false]
             ["AROUND" ["msgid=c"] 4 ["a" "b" "d" "e"] true]
             ["AROUND" ["msgid=a"] 4 ["b" "c" "d" "e"] true]
             ["BETWEEN" ["msgid=a" "msgid=e"] 5 ["b" "c" "d"] true]
             ["BETWEEN" ["msgid=e" "msgid=a"] 2 ["c" "d"] false]
             ["AFTER" ["timestamp=2026-09-08T12:00:01.000Z"] 10 ["c" "d" "e"] true]
             ["BEFORE" ["timestamp=2026-09-08T12:00:03Z"] 10 ["a" "b" "c"] true]
             ["AFTER" ["msgid=missing"] 10 [] true]]]
      (let [result (history/select-history entries command selectors limit)]
        (is (= ids (mapv #(get-in % [:message :tags "msgid"]) (:entries result))))
        (is (= complete? (:complete? result)))))
    (doseq [[command selectors limit] [["LATEST" ["*"] 0] ["TARGETS" ["*"] 1]
                                       ["BETWEEN" ["msgid=a"] 1] ["AFTER" ["*"] 1]
                                       ["LATEST" ["timestamp=no"] 2] ["LATEST" ["msgid="] 2]]]
      (is (thrown? clojure.lang.ExceptionInfo (history/select-history entries command selectors limit))))))

(deftest concurrent-bounded-ring-and-account-scopes
  (let [ring (history/ring 3)]
    (doseq [n [1 2 3]] (history/push! ring n))
    (is (= [1 2 3] (history/snapshot ring)))
    (doseq [n [4 5 6]] (history/push! ring n))
    (is (= [4 5 6] (history/snapshot ring))))
  (let [ring (history/ring 64) threads (doall (for [t (range 8)]
                                                (doto (Thread. ^Runnable #(doseq [i (range 1000)] (history/push! ring [t i]))) (.start))))]
    (doseq [thread threads] (.join ^Thread thread))
    (is (= 64 (count (history/snapshot ring))))
    (is (= 64 (count (set (history/snapshot ring)))))
    (is (= 64 (count (:items @(:state ring)))))
    (history/clear! ring)
    (is (= [] (history/snapshot ring))))
  (let [store (history/store 2 2) now (Instant/now)]
    (history/append! store "alice" "net" "#c" now {:command "PING"})
    (history/append! store "bob" "net" "#c" now {:command "PONG"})
    (is (= "PING" (get-in (history/query store "alice" "net" "#c" "LATEST" ["*"] 1) [:entries 0 :message :command])))
    (is (= [] (:entries (history/query store "mallory" "net" "#c" "LATEST" ["*"] 1))))
    (is (= 2 (count @(:buffers store))))
    (is (thrown? clojure.lang.ExceptionInfo (history/append! store "eve" "net" "#c" now {})))))

(deftest invitation-cleanup-and-transport-validation
  (let [state (-> (router/initial-state {})
                  (router/add-client "one" {})
                  (assoc-in [:channels "#room"] {:members #{} :invited #{"one" "two"}}))]
    (is (= #{"two"} (get-in (router/disconnect state "one" "bye") [:state :channels "#room" :invited]))))
  (is (thrown? Exception (history/store 0)))
  (is (thrown? Exception (history/store 1 0)))
  (is (thrown? Exception (transport/listen! {:read-timeout-ms 0} identity)))
  (is (thrown? Exception (transport/listen! {:queue-size 0} identity))))

(deftest configuration-and-hashes
  (let [hash (sasl/password-hash "s3cr3t" 4)
        toml (str "[server]\nname = 'irc.test'\nhistory_limit = 10\nallow_insecure_auth = true\n"
                  "[server.accounts.alice_o]\npassword_hash = '" hash "'\n")
        prepared (config/prepare (config/parse toml :toml))]
    (is (= hash (get-in prepared [:server :accounts "alice_o" :password-hash])))
    (is (= true (get-in prepared [:server :allow-insecure-auth?])))
    (is (= 10 (get-in prepared [:server :history-limit])))
    (is (sasl/password-matches? "s3cr3t" hash))
    (is (not (sasl/password-matches? "bad" hash)))
    (is (thrown? clojure.lang.ExceptionInfo (sasl/password-hash (apply str (repeat 37 "é")) 4)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (config/prepare {:server {:accounts {"Alice" {:password-hash hash} "alice" {:password-hash hash}}}})))
    (is (thrown? clojure.lang.ExceptionInfo (config/prepare {:server {:sts {:port 6697}}})))
    (is (thrown? clojure.lang.ExceptionInfo (config/prepare {:server {:allow-insecure-auth? true :accounts {"alice" {:password-hash hash :host "bad host"}}}})))
    (is (thrown? clojure.lang.ExceptionInfo (config/prepare {:bouncer {:users {"a" {:password-hash "plaintext"}}}}))))
  (is (= {:server {:name "irc.test"}} (config/parse "{:server {:name \"irc.test\"}}" :edn)))
  (doseq [[text type] [["#evil {}" :edn] ["{} {}" :edn] ["[server\n" :toml] ["#=(System/exit 0)" :edn]]]
    (is (thrown? Exception (config/parse text type))))
  (is (= {"+reply" "yes"} (:tags (router/render {:tags {"account" "a" "label" "x" "+reply" "yes"}} #{"message-tags"})))))
