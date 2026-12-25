(ns clojure-libs.protocols.irc.client-registration-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport]))

(deftest operator-credentials-use-the-shared-transport-policy
  (let [sent (atom [])]
    (with-redefs [transport/send! (fn [_ msg] (swap! sent conj msg))]
      (doseq [command ["PASS" "AUTHENTICATE" "OPER" "oper"]]
        (let [msg (message/message command "operator" "secret")
              peer {:state (atom {:peer :synthetic})}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Credentials require TLS"
                                (client/send! (assoc peer :config {}) msg)))
          (is (empty? @sent))
          (doseq [config [{:tls? true} {:allow-insecure-auth? true}]]
            (client/send! (assoc peer :config config) msg)
            (is (= [msg] @sent))
            (reset! sent [])))))))

(deftest registration-recovers-from-repeated-nickname-collisions
  (let [srv (server/start! {}) clients (atom [])
        start! (fn [nick]
                 (let [c (client/start! {:port (:port srv) :nick nick})]
                   (swap! clients conj c) (client/await-ready! c) c))]
    (try
      (let [occupied (start! "collision") _ (start! "collision_1") recovered (start! "collision")]
        (is (= "collision_2" (:nick @(:state recovered))))
        (is (= 2 (:nick-collisions @(:state recovered))))
        (client/send-command! recovered "NICK" "collision")
        (support/take-message! recovered (support/command? "433"))
        (is (= "collision_2" (:nick @(:state recovered))))
        (is (= "collision" (:nick @(:state occupied)))))
      (let [full "abcdefghijklmnopqrstuvwxyzabcd" _ (start! full)
            recovered (start! full)]
        (is (= "abcdefghijklmnopqrstuvwxyzab_1" (:nick @(:state recovered))))
        (is (= 30 (count (:nick @(:state recovered))))))
      (finally (doseq [c @clients] (client/close! c)) (server/stop! srv)))))

(deftest capability-ack-does-not-restart-active-sasl
  (let [events (promise)
        srv (transport/listen!
             {} (fn [peer]
                  (try
                    (dotimes [_ 3] (transport/read-message! peer))
                    (transport/send! peer (message/message "CAP" "*" "LS" "message-tags standard-replies sasl=PLAIN"))
                    (let [request (transport/read-message! peer)]
                      (transport/send! peer (message/message "CAP" "*" "ACK" "sasl"))
                      (transport/send! peer (message/message "CAP" "*" "ACK" "message-tags standard-replies"))
                      (let [start (transport/read-message! peer)]
                        (transport/send! peer (message/message "CAP" "*" "ACK" "standard-replies"))
                        (transport/send! peer (message/message "AUTHENTICATE" "+"))
                        (let [response (transport/read-message! peer)]
                          (transport/send! peer (message/message "903" "caps" "Authenticated"))
                          (let [end (transport/read-message! peer)]
                            (transport/send! peer (message/message "001" "caps" "Welcome"))
                            (deliver events [request start response end])))))
                    (while (transport/read-message! peer))
                    (catch Exception e (deliver events e)))))
        c (client/start! {:port (:port srv) :nick "caps" :allow-insecure-auth? true
                          :sasl {:username "caps" :password "synthetic-password"}})]
    (try
      (client/await-ready! c)
      (let [[request start response end] (deref events 1000 nil)]
        (is (= ["REQ" "message-tags standard-replies sasl"] (:params request)))
        (is (= ["PLAIN"] (:params start)))
        (is (not= ["PLAIN"] (:params response)))
        (is (= "AUTHENTICATE" (:command response)))
        (is (= ["END"] (:params end)))
        (is (:authenticated? @(:state c))))
      (finally (client/close! c) (transport/stop! srv)))))

(deftest cap-new-requests-only-new-desired-capabilities
  (let [events (promise)
        srv (transport/listen!
             {} (fn [peer]
                  (try
                    (dotimes [_ 3] (transport/read-message! peer))
                    (transport/send! peer (message/message "CAP" "*" "LS" "message-tags"))
                    (transport/read-message! peer)
                    (transport/send! peer (message/message "CAP" "*" "NAK" "message-tags"))
                    (transport/read-message! peer)
                    (transport/send! peer (message/message "001" "caps" "Welcome"))
                    (transport/send! peer (message/message "CAP" "caps" "NEW" "standard-replies"))
                    (deliver events (transport/read-message! peer))
                    (while (transport/read-message! peer))
                    (catch Exception e (deliver events e)))))
        c (client/start! {:port (:port srv) :nick "caps"})]
    (try
      (client/await-ready! c)
      (is (= ["REQ" "standard-replies"] (:params (deref events 1000 nil))))
      (finally (client/close! c) (transport/stop! srv)))))
