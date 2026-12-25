(ns clojure-libs.protocols.irc.client-negotiation-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net Socket]
           [java.util.concurrent ArrayBlockingQueue]))

(defn- with-peer [options f]
  (with-open [socket (Socket.)]
    (let [config (client/validate-config options)
          c {:config config :state (atom {:peer {:socket socket} :status :registering :nick (:nick config)
                                          :nick-collisions 0 :caps #{} :advertised {} :cap-phase :ls
                                          :cap-pending [] :authenticated? false})
             :messages (ArrayBlockingQueue. 256) :handlers (atom {}) :ready (promise)}
          sent (atom [])]
      (with-redefs [transport/send! (fn [_ msg] (message/format msg) (swap! sent conj msg))]
        (f c sent)))))

(defn- dispatch! [c command & params]
  (#'client/dispatch! c (apply message/message command params)))

(defn- cap! [c command text] (dispatch! c "CAP" "*" command text))
(defn- requests [sent] (filterv #(and (= "CAP" (:command %)) (= "REQ" (message/param % 0))) @sent))
(defn- ends [sent] (filterv #(and (= "CAP" (:command %)) (= "END" (message/param % 0))) @sent))
(defn- auth [sent] (filterv #(= "AUTHENTICATE" (:command %)) @sent))
(defn- names [request] (str/split (message/trailing request) #" +"))

(def extra-caps (mapv #(str "test/" % "/" (apply str (repeat 45 "x"))) (range 6)))

(defn- advertise! [c defaults sasl?]
  (dispatch! c "CAP" "*" "LS" "*" (str/join " " defaults))
  (try
    (cap! c "LS" (str/join " " (cond-> extra-caps sasl? (conj "sasl=PLAIN"))))
    :ok
    (catch clojure.lang.ExceptionInfo e (ex-message e))))

(deftest maximum-length-nickname-retries-are-distinct-and-bounded
  (doseq [nick [(str "a" (apply str (repeat 29 "_")))
                (apply str (repeat 30 "_"))
                (str (apply str (repeat 28 "a")) "_1")]]
    (with-peer {:nick nick}
      (fn [c sent]
        (client/send-command! c "NICK" nick)
        (dispatch! c "433" "*" nick "Nickname in use")
        (let [retry (message/param (peek @sent) 0)]
          (is (not= nick retry))
          (is (message/valid-nick? retry))
          (is (<= (count retry) 30))
          (dispatch! c "001" retry "Welcome")
          (let [before @sent]
            (dispatch! c "433" retry nick "Registered collision")
            (is (= before @sent))
            (is (= retry (:nick @(:state c))))))))
    (with-peer {:nick nick}
      (fn [c sent]
        (client/send-command! c "NICK" nick)
        (let [limit (loop [attempts 0]
                      (if (= attempts 31) :unbounded
                          (let [result (try (dispatch! c "433" "*" nick "Nickname in use") :retry
                                            (catch clojure.lang.ExceptionInfo e (ex-message e)))]
                            (if (= :retry result) (recur (inc attempts)) result))))
              nicks (map #(message/param % 0) @sent)]
          (is (= "Nickname collision limit exceeded" limit))
          (is (<= 2 (count nicks) 30))
          (is (= (count nicks) (count (distinct nicks))))
          (is (every? message/valid-nick? nicks)))))))

(deftest large-cap-requests-wait-for-all-ack-and-nak-batches
  (is (= 317 (message/utf8-size (str/join " " extra-caps))))
  (with-peer {:requested-caps extra-caps}
    (fn [c sent]
      (let [result (advertise! c client/default-caps false)]
        (is (= :ok result))
        (when (= :ok result)
          (let [[first-batch second-batch :as batches] (requests sent)]
            (is (= 2 (count batches)))
            (is (= (concat client/default-caps extra-caps) (mapcat names batches)))
            (is (every? #(<= (message/utf8-size (message/format %)) 510) @sent))
            (cap! c "NAK" (message/trailing second-batch))
            (is (empty? (ends sent)))
            (cap! c "ACK" (message/trailing first-batch))
            (is (= 1 (count (ends sent))))
            (is (empty? (:cap-pending @(:state c))))
            (is (= (set (names first-batch)) (:caps @(:state c))))
            (cap! c "ACK" (message/trailing first-batch))
            (cap! c "NAK" (message/trailing second-batch))
            (is (= 1 (count (ends sent))))))))))

(deftest sasl-batches-partial-acks-and-dynamic-capabilities
  (let [defaults (remove #{"away-notify"} client/default-caps)]
    (with-peer {:requested-caps extra-caps :allow-insecure-auth? true
                :sasl {:username "caps" :password "synthetic-password"}}
      (fn [c sent]
        (let [result (advertise! c defaults true)]
          (is (= :ok result))
          (when (= :ok result)
            (let [[first-batch second-batch :as batches] (requests sent)
                  first-names (names first-batch)]
              (is (= 2 (count batches)))
              (is (= (concat defaults extra-caps ["sasl"]) (mapcat names batches)))
              (cap! c "ACK" (message/trailing second-batch))
              (cap! c "ACK" (message/trailing second-batch))
              (is (empty? (auth sent)))
              (is (empty? (ends sent)))
              (cap! c "ACK" (str/join " " (butlast first-names)))
              (is (empty? (auth sent)))
              (cap! c "NAK" (last first-names))
              (is (= [["PLAIN"]] (map :params (auth sent))))
              (cap! c "ACK" "sasl")
              (is (= 1 (count (auth sent))))
              (cap! c "NEW" "away-notify")
              (cap! c "NEW" "away-notify")
              (is (= 3 (count (requests sent))))
              (is (= "away-notify" (message/trailing (peek (requests sent)))))
              (dispatch! c "AUTHENTICATE" "+")
              (dispatch! c "903" "caps" "Authenticated")
              (is (:authenticated? @(:state c)))
              (is (= 2 (count (auth sent))))
              (is (empty? (ends sent)))
              (cap! c "DEL" "away-notify")
              (is (empty? (:cap-pending @(:state c))))
              (is (= 1 (count (ends sent))))
              (cap! c "ACK" "sasl away-notify")
              (is (not (contains? (:caps @(:state c)) "away-notify")))
              (is (= 2 (count (auth sent))))
              (is (= 1 (count (ends sent))))
              (cap! c "NEW" "away-notify")
              (is (= 4 (count (requests sent))))
              (cap! c "NAK" "away-notify")
              (is (empty? (:cap-pending @(:state c))))
              (cap! c "NEW" "away-notify")
              (cap! c "ACK" "away-notify")
              (is (contains? (:caps @(:state c)) "away-notify"))
              (cap! c "DEL" "away-notify")
              (is (not (contains? (:caps @(:state c)) "away-notify")))
              (is (= 2 (count (auth sent))))
              (is (= 1 (count (ends sent))))
              (is (every? #(<= (message/utf8-size (message/format %)) 510) @sent)))))))))

(deftest batched-sasl-stays-fail-closed
  (doseq [[command text] [["NAK" "sasl"] ["ACK" "-sasl"] ["DEL" "sasl"]]]
    (with-peer {:requested-caps extra-caps :allow-insecure-auth? true
                :sasl {:username "caps" :password "synthetic-password"}}
      (fn [c sent]
        (let [result (advertise! c client/default-caps true)]
          (is (= :ok result))
          (when (= :ok result)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SASL" (cap! c command text)))
            (is (not (:authenticated? @(:state c))))
            (is (empty? (auth sent)))
            (is (empty? (ends sent)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before required SASL"
                                  (dispatch! c "001" "caps" "Premature welcome")))))))))
