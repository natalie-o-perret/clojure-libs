(ns clojure-libs.protocols.irc.dcc-negotiation-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure-libs.protocols.irc.cli :as cli]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.dcc :as dcc]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.xdcc :as xdcc])
  (:import [java.io DataOutputStream RandomAccessFile]
           [java.net InetAddress ServerSocket Socket]
           [java.nio.file Files OpenOption Path]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays]))

(defn- directory! [^Path parent name]
  (Files/createDirectory (.resolve parent ^String name) (make-array FileAttribute 0)))
(defn- write! [^Path path bytes] (Files/write path ^bytes bytes (make-array OpenOption 0)))
(defn- origin [nick] {:nick nick :user nick :host "fixture.test"})
(defn- incoming [nick target wire]
  (assoc (message/message "PRIVMSG" target (dcc/encode-ctcp "DCC" wire)) :prefix (origin nick)))
(defn- loopback? [^InetAddress address] (.isLoopbackAddress address))

(deftest negotiated-active-and-passive-transfers
  (let [dir (support/temp-dir)]
    (try
      (doseq [passive? [false true] [size offset] [[0 0] [50000 0] [50000 17001] [20 20]]]
        (testing (str "passive=" passive? " size=" size " offset=" offset)
          (let [name (str "data-" passive? "-" size "-" offset ".bin")
                source (.resolve dir name) dest (directory! dir (str "dest-" name))
                bytes (byte-array (map #(unchecked-byte (mod % 251)) (range size)))
                _ (write! source bytes)
                _ (when (pos? offset) (write! (.resolve dest name) (Arrays/copyOf bytes offset)))
                sm (dcc/manager 2) rm (dcc/manager 2) sent (atom [])
                sender (dcc/send! (str source)
                                  {:manager sm :passive? passive? :timeout-ms 3000 :allow-address? loopback?
                                   :peer "receiver" :local-nick "sender" :origin (origin "receiver")
                                   :send-message! #(do (swap! sent conj (message/trailing %))
                                                       (dcc/handle-message! rm (assoc % :prefix (origin "sender"))))})]
            (try
              (is (= sender (dcc/get-session sm (:id sender))))
              (let [receiver (dcc/receive! (:offer sender) (str dest)
                                           {:manager rm :offset offset :timeout-ms 3000 :allow-address? loopback?
                                            :peer "sender" :local-nick "receiver" :origin (origin "sender")
                                            :send-message! #(do (swap! sent conj (message/trailing %))
                                                                (dcc/handle-message! sm (assoc % :prefix (origin "receiver"))))})]
                (is (= :completed (:status (dcc/await! receiver 5000))))
                (is (= :completed (:status (dcc/await! sender 5000))))
                (is (= size (:transferred @(:state receiver)) (:transferred @(:state sender)))))
              (is (Arrays/equals bytes (Files/readAllBytes (.resolve dest name))))
              (is (= (pos? offset) (boolean (some #(re-find #"DCC RESUME " %) @sent))))
              (is (= (pos? offset) (boolean (some #(re-find #"DCC ACCEPT " %) @sent))))
              (is (support/eventually #(and (empty? (dcc/sessions sm)) (empty? (dcc/sessions rm)))))
              (finally (dcc/close! sm) (dcc/close! rm))))))
      (finally (support/delete-temp! dir)))))

(deftest passive-token-and-origin-ownership
  (let [dir (support/temp-dir) manager (dcc/manager 3)
        listener (ServerSocket. 0 10 (InetAddress/getLoopbackAddress))]
    (try
      (let [source (.resolve dir "same.bin") _ (write! source (byte-array 20))
            options {:manager manager :passive? true :peer "receiver" :local-nick "sender"
                     :origin (origin "receiver") :send-message! identity :timeout-ms 3000 :allow-address? loopback?}
            a (dcc/send! (str source) (assoc options :token 101))
            b (dcc/send! (str source) (assoc options :token 102))
            reverse (assoc (:offer b) :port (.getLocalPort listener))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already owned"
                              (dcc/send! (str source) (assoc options :token 101))))
        (doseq [msg [(incoming "other" "sender" (dcc/format-send reverse))
                     (incoming "receiver" "other-target" (dcc/format-send reverse))
                     (incoming "receiver" "#channel" (dcc/format-send reverse))
                     (assoc-in (incoming "receiver" "sender" (dcc/format-send reverse)) [:prefix :host] "impostor.test")
                     (incoming "receiver" "sender" (dcc/format-send (assoc reverse :token 103)))
                     (incoming "receiver" "sender" (dcc/format-send (assoc reverse :filename "other.bin")))
                     (incoming "receiver" "sender" (dcc/format-send (assoc reverse :size 21)))
                     (incoming "receiver" "sender" (dcc/format-send (assoc reverse :address "8.8.8.8")))
                     (incoming "receiver" "sender" (dcc/format-send (:offer b)))
                     (incoming "receiver" "sender" "SEND same.bin host.test 1 20 102")
                     (incoming "receiver" "sender" "RESUME same.bin 0 21 102")
                     (incoming "receiver" "sender" "RESUME same.bin 0 10 101 extra")]]
          (is (not (dcc/handle-message! manager msg)))
          (is (not (realized? (:response a))))
          (is (not (realized? (:response b)))))
        (let [msg (incoming "receiver" "sender" "RESUME same.bin 0 10 102")]
          (is (true? (dcc/handle-message! manager msg)))
          (is (= 0 (:offset @(:state a))))
          (is (= 10 (:offset @(:state b))))
          (is (not (dcc/handle-message! manager msg))))
        (is (true? (dcc/handle-message! manager (incoming "receiver" "sender" (dcc/format-send reverse)))))
        (is (= 102 (:token @(:response b))))
        (is (not (realized? (:response a))))
        (is (not (dcc/handle-message! manager (incoming "receiver" "sender" (dcc/format-send reverse)))))
        (dcc/cancel! a)
        (is (thrown? Exception (dcc/await! a 1000)))
        (is (= :cancelled (:status @(:state a)))))
      (finally (dcc/close! manager) (.close listener) (support/delete-temp! dir)))))

(deftest resume-accept-must-match-the-explicit-request
  (let [dir (support/temp-dir) manager (dcc/manager 2) request (promise)]
    (try
      (let [dest (directory! dir "dest") other (directory! dir "other")
            _ (write! (.resolve dest "partial.bin") (byte-array [1 2 3 4]))
            _ (write! (.resolve other "partial.bin") (byte-array [1 2 3 4]))
            offer (dcc/parse-send "partial.bin 2130706433 12345 20")
            options {:manager manager :offset 4 :timeout-ms 2000 :allow-address? loopback?
                     :peer "sender" :local-nick "receiver" :origin (origin "sender")
                     :send-message! #(deliver request %)}
            receiver (dcc/receive! offer (str dest) options)]
        (is (map? (deref request 1000 nil)))
        (is (= "RESUME partial.bin 12345 4" (:args (dcc/decode-ctcp (message/trailing @request)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already owned"
                              (dcc/receive! offer (str other) options)))
        (doseq [wire ["ACCEPT partial.bin 12345 5" "ACCEPT other.bin 12345 4"
                      "ACCEPT partial.bin 12346 4" "ACCEPT partial.bin 12345 4 9"
                      "ACCEPT partial.bin 12345 -1" "ACCEPT partial.bin 12345 9223372036854775808"
                      "ACCEPT partial.bin 12345 4 extra" "SEND unsolicited.bin 2130706433 1 10"]]
          (is (not (dcc/handle-message! manager (incoming "sender" "receiver" wire))))
          (is (nil? @(:socket receiver)))
          (is (not (realized? (:response receiver)))))
        (is (not (dcc/handle-message! manager (incoming "other" "receiver" "ACCEPT partial.bin 12345 4"))))
        (is (= 4 (Files/size (.resolve dest "partial.bin"))))
        (dcc/cancel! receiver)
        (is (thrown? Exception (dcc/await! receiver 1000)))
        (is (empty? (dcc/sessions manager))))
      (finally (dcc/close! manager) (support/delete-temp! dir)))))

(deftest sparse-large-files-resume-and-ack-wrap
  (let [dir (support/temp-dir)]
    (try
      (doseq [offset [4294967290 4294967313]]
        (let [name (str "large-" offset ".bin") source (.resolve dir name)
              dest (directory! dir (str "dest-" offset)) tail (byte-array (range 64)) size (+ offset (alength tail))]
          (with-open [file (RandomAccessFile. (str source) "rw")]
            (.setLength file size) (.seek file offset) (.write file tail))
          (with-open [file (RandomAccessFile. (str (.resolve dest name)) "rw")] (.setLength file offset))
          (let [sm (dcc/manager 1) rm (dcc/manager 1)
                sender (dcc/send! (str source) {:manager sm :timeout-ms 3000 :peer "receiver" :local-nick "sender"
                                                :origin (origin "receiver")
                                                :send-message! #(dcc/handle-message! rm (assoc % :prefix (origin "sender")))})
                receiver (dcc/receive! (:offer sender) (str dest)
                                       {:manager rm :offset offset :max-bytes size :timeout-ms 3000 :allow-address? loopback?
                                        :peer "sender" :local-nick "receiver" :origin (origin "sender")
                                        :send-message! #(dcc/handle-message! sm (assoc % :prefix (origin "receiver")))})]
            (try
              (is (= size (:size (dcc/parse-send (dcc/format-send (:offer sender))))))
              (is (= size (:transferred (dcc/await! receiver 5000)) (:transferred (dcc/await! sender 5000))))
              (is (= size (Files/size (.resolve dest name))))
              (with-open [file (RandomAccessFile. (str (.resolve dest name)) "r")]
                (.seek file offset)
                (let [actual (byte-array (alength tail))] (.readFully file actual) (is (Arrays/equals tail actual))))
              (finally (dcc/cancel! sender) (dcc/cancel! receiver))))))
      (let [offset 4294967290 source (.resolve dir "split-ack.bin") size (+ offset 20)]
        (with-open [file (RandomAccessFile. (str source) "rw")] (.setLength file size))
        (let [sender (dcc/send! (str source) {:offset offset :timeout-ms 2000})]
          (try
            (with-open [socket (Socket. "127.0.0.1" (get-in sender [:offer :port]))]
              (.setSoTimeout socket 2000)
              (is (= 20 (alength (.readNBytes (.getInputStream socket) 20))))
              (let [out (DataOutputStream. (.getOutputStream socket))]
                (doseq [n [4294967293 4294967306 size]] (.writeInt out (unchecked-int n)) (.flush out)))
              (is (= size (:transferred (dcc/await! sender 3000)))))
            (finally (dcc/cancel! sender)))))
      (is (= Long/MAX_VALUE (:size (dcc/parse-send (str "max.bin 1 1 " Long/MAX_VALUE)))))
      (is (= Long/MAX_VALUE (:offset (dcc/parse-resume (str "RESUME max.bin 1 " Long/MAX_VALUE)))))
      (is (thrown? Exception (dcc/parse-send "overflow.bin 1 1 9223372036854775808")))
      (finally (support/delete-temp! dir)))))

(deftest symlink-destinations-and-pending-session-limits
  (let [dir (support/temp-dir) manager (dcc/manager 1)]
    (try
      (let [source (.resolve dir "safe.bin") _ (write! source (byte-array [1 2 3]))
            dest (directory! dir "dest") link (.resolve dest "safe.bin")
            sender (dcc/send! (str source) {:manager manager :timeout-ms 2000})]
        (Files/createSymbolicLink link source (make-array FileAttribute 0))
        (is (thrown? Exception (dcc/receive! (:offer sender) (str dest) {:allow-address? loopback?})))
        (is (thrown? Exception (dcc/receive! (:offer sender) (str dest) {:offset 3 :allow-address? loopback?})))
        (is (thrown? Exception (dcc/send! (str link) {})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No free DCC slots" (dcc/send! (str source) {:manager manager})))
        (is (= 1 (count (dcc/sessions manager))))
        (dcc/cancel! sender)
        (is (thrown? Exception (dcc/await! sender 1000)))
        (is (empty? (dcc/sessions manager)))
        (is (Arrays/equals (byte-array [1 2 3]) (Files/readAllBytes source))))
      (finally (dcc/close! manager) (support/delete-temp! dir)))))

(deftest negotiation-and-passive-listeners-time-out
  (let [dir (support/temp-dir) manager (dcc/manager 2)]
    (try
      (let [source (.resolve dir "timeout.bin") _ (write! source (byte-array [1 2 3 4]))
            options {:manager manager :peer "peer" :local-nick "local" :send-message! identity
                     :allow-address? loopback? :timeout-ms 50}
            sender (dcc/send! (str source) (assoc options :passive? true))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"negotiation timed out" (dcc/await! sender 2000)))
        (is (= :failed (:status @(:state sender))))
        (is (nil? @(:socket sender)))
        (let [dest (directory! dir "passive") receiver (dcc/receive! (:offer sender) (str dest) options)]
          (is (thrown? java.net.SocketTimeoutException (dcc/await! receiver 2000)))
          (is (= :failed (:status @(:state receiver)))))
        (let [dest (directory! dir "resume") _ (write! (.resolve dest "timeout.bin") (byte-array [1 2]))
              receiver (dcc/receive! (:offer sender) (str dest) (assoc options :offset 2))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"negotiation timed out" (dcc/await! receiver 2000)))
          (is (= 2 (Files/size (.resolve dest "timeout.bin"))))
          (is (nil? @(:socket receiver)))))
      (is (empty? (dcc/sessions manager)))
      (finally (dcc/close! manager) (support/delete-temp! dir)))))

(deftest cli-active-passive-and-negotiated-resume
  (let [dir (support/temp-dir) srv (server/start! {}) bot-client (client/start! {:port (:port srv) :nick "packbot"})]
    (try
      (client/await-ready! bot-client)
      (doseq [passive? [false true] offset [0 5]]
        (let [name (str "pack-" passive? "-" offset ".txt") source (.resolve dir name)
              dest (directory! dir (str "dest-" name)) text "test pack contents"
              _ (spit (str source) text)
              _ (when (pos? offset) (spit (str (.resolve dest name)) (subs text 0 offset)))
              bot (xdcc/bot {:bind "127.0.0.1" :passive? passive? :allow-address? loopback? :timeout-ms 3000} 1)
              handler (fn [c msg]
                        (doseq [response (xdcc/handle-message! bot msg #(client/send! c %))] (client/send! c response)))]
          (try
            (xdcc/add-pack! bot 1 (str source))
            (reset! (:handlers bot-client) {"PRIVMSG" [handler]})
            (let [result (cli/download! {:client {:port (:port srv) :nick (str "receiver" passive? offset)}
                                         :xdcc {:bot "packbot" :pack 1 :dest (str dest) :offset offset
                                                :timeout-ms 5000 :allow-private-dcc? true}})]
              (is (= :completed (:status result)))
              (is (= (count text) (:transferred result)))
              (is (= text (slurp (str (.resolve dest name))))))
            (is (nil? (:callback-error @(:state bot-client))))
            (finally (xdcc/close! bot)))))
      (finally (client/close! bot-client) (server/stop! srv) (support/delete-temp! dir)))))
