(ns clojure-libs.protocols.irc.bouncer-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.bouncer :as bouncer]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.history :as history]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net Socket]))

(defn- downstream! [bnc nick credentials & [options]]
  (let [c (client/start! (merge {:port (:port bnc) :nick nick :password credentials :allow-insecure-auth? true} options))]
    (try (client/await-ready! c) c (catch Exception e (client/close! c) (throw e)))))

(defn- history-texts [bnc user network]
  (mapv #(message/trailing (:message %))
        (history/snapshot (get-in @(:sessions bnc) [[user network] :history]))))

(defn- drain-for [c ms]
  (let [deadline (+ (System/nanoTime) (* ms 1000000))]
    (loop [messages []]
      (if (< (System/nanoTime) deadline)
        (if-let [msg (client/receive! c 10)] (recur (conj messages msg)) (recur messages)) messages))))

(defn- sync-upstream! [bnc account network]
  (let [upstream (bouncer/upstream bnc account network)]
    (is (support/eventually #(= :registered (:status @(:state upstream)))))
    (client/send-command! upstream "PING" "upstream-barrier")
    (support/take-message! upstream #(and (= "PONG" (:command %)) (= "upstream-barrier" (message/trailing %))))
    upstream))

(deftest actual-bouncer-replay-reconnect-and-account-isolation
  (let [srv (server/start! {})
        a-config {:host "127.0.0.1" :port (:port srv) :nick "aliceup" :channels ["#alice"] :reconnect-delay-ms 50}
        b-config {:host "127.0.0.1" :port (:port srv) :nick "bobup" :channels ["#bob"] :reconnect-delay-ms 50}
        bnc (bouncer/start! {:allow-insecure-auth? true :history-limit 10 :replay-limit 10
                             :users {"alice" {:password-hash (sasl/password-hash "alice-pass" 4) :networks {"net" a-config}}
                                     "bob" {:password-hash (sasl/password-hash "bob-pass" 4) :networks {"net" b-config}}}})
        actor (client/start! {:port (:port srv) :nick "writer"})
        clients (atom [])]
    (try
      (client/await-ready! actor)
      (let [a (downstream! bnc "desktop" "alice/net:alice-pass")
            b (downstream! bnc "desktop" "bob/net:bob-pass")]
        (swap! clients into [a b])
        (support/take-message! a #(and (= "366" (:command %)) (= "#alice" (message/param % 1))))
        (support/take-message! b #(and (= "366" (:command %)) (= "#bob" (message/param % 1))))
        (is (= "aliceup" (:nick @(:state a))))
        (is (= "bobup" (:nick @(:state b))))
        (client/send-command! actor "PRIVMSG" "aliceup" "alice-secret")
        (client/send-command! actor "PRIVMSG" "bobup" "bob-secret")
        (support/take-message! a (support/text? "alice-secret"))
        (support/take-message! b (support/text? "bob-secret"))
        (is (= ["alice-secret"] (history-texts bnc "alice" "net")))
        (is (= ["bob-secret"] (history-texts bnc "bob" "net")))
        (client/close! a)
        (is (support/eventually #(empty? (get-in @(:sessions bnc) [["alice" "net"] :downstreams]))))
        (is (= :registered (:status @(:state (bouncer/upstream bnc "alice" "net")))))
        (client/send-command! actor "PRIVMSG" "aliceup" "while-offline")
        (is (support/eventually #(some #{"while-offline"} (history-texts bnc "alice" "net")))))
      (let [a2 (downstream! bnc "mobile" "alice/net:alice-pass")
            b2 (downstream! bnc "mobile" "bob/net:bob-pass")
            a3 (downstream! bnc "legacy" "alice/net:alice-pass" {:disable-default-caps? true})]
        (swap! clients into [a2 b2 a3])
        (support/take-message! a2 #(and (= "JOIN" (:command %)) (= "#alice" (message/param % 0))))
        (is (= "while-offline" (message/trailing (support/take-message! a2 (support/text? "while-offline")))))
        (support/take-message! b2 (support/text? "bob-secret"))
        (let [messages (drain-for b2 100)]
          (is (not-any? (support/text? "alice-secret") messages))
          (is (not-any? (support/text? "while-offline") messages)))
        (client/send-command! b2 "CHATHISTORY" "LATEST" "writer" "*" "10")
        (let [start (support/take-message! b2 (support/command? "BATCH")) batch (subs (message/param start 0) 1)
              entry (support/take-message! b2 #(= batch (get-in % [:tags "batch"])))]
          (is (= "bob-secret" (message/trailing entry)))
          (is (= (str "-" batch) (message/param (support/take-message! b2 (support/command? "BATCH")) 0))))
        (client/send-command! b2 "CHATHISTORY" "LATEST" "#alice" "*" "10")
        (support/take-message! b2 (support/command? "442"))
        (support/take-message! a3 (support/text? "while-offline"))
        (client/send-command! a3 "PRIVMSG" "writer" "from-second-device")
        (support/take-message! actor (support/text? "from-second-device"))
        (support/take-message! a2 (support/text? "from-second-device"))
        (is (not-any? (support/text? "from-second-device") (drain-for a3 100)))
        (is (= 1 (count (filter #{"from-second-device"} (history-texts bnc "alice" "net")))))
        (let [upstream (bouncer/upstream bnc "alice" "net") registrations (atom 0)]
          (client/on! upstream "001" (fn [_ _] (swap! registrations inc)))
          (transport/close-peer! (:peer @(:state upstream)))
          (is (support/eventually #(pos? @registrations)))
          (is (support/eventually #(contains? (get-in @(:sessions bnc) [["alice" "net"] :channels]) "#alice")))
          (is (= ["alice-secret" "while-offline" "from-second-device"] (history-texts bnc "alice" "net")))
          (is (nil? (:callback-error @(:state upstream))))
          (client/send-command! actor "PRIVMSG" "aliceup" "after-reconnect")
          (support/take-message! a2 (support/text? "after-reconnect")))
        (with-open [socket (Socket. "127.0.0.1" (:port bnc))]
          (.write (.getOutputStream socket) (sasl/bytes ":spoof PRIVMSG writer :bad\r\n"))
          (.setSoTimeout socket 2000)
          (is (= -1 (.read (.getInputStream socket)))))
        (client/send-command! a2 "PING" "still-attached")
        (support/take-message! a2 (support/command? "PONG")))
      (doseq [credentials ["bob/net:alice-pass" "alice/missing:alice-pass" "alice/net:bad" "unknown/net:bad"]]
        (let [c (client/start! {:port (:port bnc) :nick "intruder" :password credentials :allow-insecure-auth? true})]
          (try (is (thrown? Exception (client/await-ready! c)))
               (finally (client/close! c)))))
      (is (= 2 (count @(:sessions bnc))))
      (finally
        (doseq [c @clients] (client/close! c))
        (client/close! actor)
        (bouncer/stop! bnc)
        (server/stop! srv)))
    (is (empty? @(:connections bnc)))
    (is (every? #(= :stopped (:status @(:state (:client %)))) (vals @(:sessions bnc))))))

(deftest bouncer-validates-before-listening
  (let [hash (sasl/password-hash "secret" 4)]
    (is (thrown? Exception (bouncer/start! {:users {"a" {:password-hash hash :networks {"net" {:nick "safe"}}}}})))
    (is (thrown? Exception (bouncer/start! {:allow-insecure-auth? true
                                            :users {"a" {:password-hash hash :networks {"net" {:password "unsafe"}}}}})))
    (is (thrown? Exception (bouncer/start! {:allow-insecure-auth? true
                                            :users {"a" {:password-hash hash :networks {"net" {:nick "bad nick"}}}}})))))

(deftest adding-replay-metadata-cannot-overflow-valid-upstream-tags
  (let [full {:command "PRIVMSG" :params ["nick" "hello"] :tags {"tag" (apply str (repeat 4090 "x"))}}
        small (assoc full :tags {"tag" "small"})]
    (is (= full (#'bouncer/stamp-message full)))
    (is (string? (message/format (#'bouncer/stamp-message full))))
    (is (some? (get-in (#'bouncer/stamp-message small) [:tags "time"])))))

(deftest explicit-motd-requests-survive-initial-filtering-and-reconnect
  (let [srv (server/start! {:motd "First line\nSecond line"})
        network (fn [nick] {:port (:port srv) :nick nick :reconnect-delay-ms 50})
        hash (sasl/password-hash "secret" 4)
        bnc (bouncer/start! {:allow-insecure-auth? true
                             :users {"alice" {:password-hash hash :networks {"one" (network "aliceone") "two" (network "alicetwo")}}
                                     "bob" {:password-hash hash :networks {"one" (network "bobone")}}}})
        clients (atom [])
        motd? #(#{"375" "372" "376" "422"} (:command %))]
    (try
      (doseq [[account net] [["alice" "one"] ["alice" "two"] ["bob" "one"]]]
        (let [c (downstream! bnc "device" (str account "/" net ":secret"))]
          (swap! clients conj [account net c])
          (sync-upstream! bnc account net)
          (client/send-command! c "PING" "attached-barrier")
          (let [initial (support/messages-through! c (support/command? "PONG"))]
            (is (= ["376"] (mapv :command (filter motd? initial)))))))
      (doseq [[_ _ c] @clients]
        (dotimes [_ 2]
          (client/send-command! c "MOTD")
          (let [replies (support/messages-through! c (support/command? "376"))]
            (is (= ["375" "372" "372" "376"] (mapv :command replies)))
            (is (= ["First line" "Second line"] (mapv message/trailing (filter (support/command? "372") replies))))))
        (doseq [[_ _ other] @clients :when (not (identical? c other))]
          (client/send-command! other "PING" "other-session-barrier")
          (is (not-any? motd? (support/messages-through! other (support/command? "PONG"))))))
      (let [[account net c] (first @clients)
            upstream (bouncer/upstream bnc account net) registrations (atom 0)]
        (client/on! upstream "001" (fn [_ _] (swap! registrations inc)))
        (transport/close-peer! (:peer @(:state upstream)))
        (is (support/eventually #(pos? @registrations)))
        (sync-upstream! bnc account net)
        (client/send-command! c "PING" "reconnected-barrier")
        (is (not-any? motd? (support/messages-through! c (support/command? "PONG"))))
        (doseq [[_ _ c] @clients]
          (client/send-command! c "MOTD")
          (is (= ["375" "372" "372" "376"]
                 (mapv :command (support/messages-through! c (support/command? "376")))))))
      (finally
        (doseq [[_ _ c] @clients] (client/close! c))
        (bouncer/stop! bnc)
        (server/stop! srv)))))
