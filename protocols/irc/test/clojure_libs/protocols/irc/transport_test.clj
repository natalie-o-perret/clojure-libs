(ns clojure-libs.protocols.irc.transport-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.io ByteArrayInputStream IOException OutputStream]
           [java.net Socket]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent CountDownLatch]))

(defn- blocked-peer [queue-size]
  (let [entered (promise) release (CountDownLatch. 1) events (atom []) socket-closed? (atom false) failure (atom nil)
        write! (fn [bytes offset length]
                 (deliver entered true)
                 (.await release)
                 (when (or @socket-closed? (= :write @failure)) (throw (IOException. "Blocked writer closed")))
                 (swap! events conj [:write (String. ^bytes bytes (int offset) (int length) StandardCharsets/UTF_8)]))
        out (proxy [OutputStream] []
              (write
                ([value] (let [bytes (if (number? value) (byte-array [(unchecked-byte value)]) value)]
                           (write! bytes 0 (alength ^bytes bytes))))
                ([bytes offset length] (write! bytes offset length)))
              (flush []
                (when (= :flush @failure) (throw (IOException. "Flush failed")))
                (swap! events conj :flush)))
        socket (proxy [Socket] []
                 (setSoTimeout [_])
                 (setTcpNoDelay [_])
                 (getInputStream [] (ByteArrayInputStream. (byte-array 0)))
                 (getOutputStream [] out)
                 (close []
                   (when (compare-and-set! socket-closed? false true)
                     (swap! events conj :close)
                     (.countDown release))))]
    {:peer (transport/peer socket {:queue-size queue-size}) :entered entered :release release :events events :failure failure}))

(defn- writer-stopped! [peer]
  (let [^Thread writer @(:writer peer)]
    (.join writer 2000)
    (is (not (.isAlive writer)))))

(deftest drain-barrier-preserves-fifo-and-flushes-before-close
  (let [{:keys [peer entered release events]} (blocked-peer 4)]
    (try
      (transport/send! peer (message/message "PING" "one"))
      (is (= true (deref entered 2000 :timeout)))
      (transport/send! peer (message/message "PING" "two"))
      (transport/send! peer (message/message "ERROR" "bye"))
      (transport/drain-close! peer 5000)
      (is @(:draining? peer))
      (is (not @(:closed? peer)))
      (is (= 3 (.size ^java.util.concurrent.ArrayBlockingQueue (:queue peer))))
      (is (false? (transport/enqueue! peer (message/message "PING" "late"))))
      (is (thrown? clojure.lang.ExceptionInfo (transport/send! peer (message/message "PING" "late"))))
      (is (not @(:closed? peer)))
      (transport/drain-close! peer 5000)
      (is (= 3 (.size ^java.util.concurrent.ArrayBlockingQueue (:queue peer))))
      (.countDown release)
      (is (= true (deref (:closed peer) 2000 :timeout)))
      (writer-stopped! peer)
      (is (= [[:write "PING one\r\n"] :flush [:write "PING two\r\n"] :flush
              [:write "ERROR bye\r\n"] :flush :flush :close] @events))
      (finally (.countDown release) (transport/close-peer! peer)))))

(deftest drain-deadline-and-immediate-close-interrupt-stalled-writers
  (doseq [immediate? [false true]]
    (let [{:keys [peer entered release events]} (blocked-peer 2)]
      (try
        (transport/send! peer (message/message "PING" "blocked"))
        (is (= true (deref entered 2000 :timeout)))
        (transport/drain-close! peer (if immediate? 10000 50))
        (when immediate?
          (transport/close-peer! peer)
          (is @(:closed? peer)))
        (is (= true (deref (:closed peer) 2000 :timeout)))
        (writer-stopped! peer)
        (is (= [:close] @events))
        (finally (.countDown release) (transport/close-peer! peer))))))

(deftest full-queues-close-without-waiting-for-the-drain-deadline
  (doseq [drain? [false true]]
    (let [{:keys [peer entered release events]} (blocked-peer 1)]
      (try
        (transport/send! peer (message/message "PING" "blocked"))
        (is (= true (deref entered 2000 :timeout)))
        (transport/send! peer (message/message "ERROR" "queued"))
        (if drain? (transport/drain-close! peer 10000)
            (is (thrown? clojure.lang.ExceptionInfo (transport/send! peer (message/message "PING" "full")))))
        (is (= true (deref (:closed peer) 2000 :timeout)))
        (writer-stopped! peer)
        (is (= [:close] @events))
        (finally (.countDown release) (transport/close-peer! peer))))))

(deftest write-and-flush-failures-close-before-the-drain-deadline
  (doseq [phase [:write :flush]]
    (let [{:keys [peer entered release failure]} (blocked-peer 2)]
      (try
        (transport/send! peer (message/message "ERROR" "bye"))
        (is (= true (deref entered 2000 :timeout)))
        (transport/drain-close! peer 10000)
        (reset! failure phase)
        (.countDown release)
        (is (= true (deref (:closed peer) 2000 :timeout)))
        (writer-stopped! peer)
        (is (instance? IOException @(:write-error peer)))
        (finally (.countDown release) (transport/close-peer! peer))))))

(deftest stop-and-read-timeout-preempt-stalled-drains-and-clean-up-sessions
  (doseq [reason [:stop :read-timeout]]
    (let [thread! transport/thread! gate (CountDownLatch. 1) accepted (promise)]
      (with-redefs [transport/thread! (fn [name f]
                                        (thread! name (if (= "irc-writer" name)
                                                        #(try (.await gate) (f) (catch InterruptedException _)) f)))]
        (let [srv (transport/listen!
                   {:read-timeout-ms (if (= :read-timeout reason) 50 60000)}
                   (fn [peer]
                     (transport/send! peer (message/message "ERROR" "queued"))
                     (transport/drain-close! peer 10000)
                     (deliver accepted peer)
                     (transport/read-message! peer)))]
          (try
            (with-open [socket (Socket. "127.0.0.1" (:port srv))]
              (.setSoTimeout socket 2000)
              (let [peer (deref accepted 2000 nil)]
                (is (some? peer))
                (when peer
                  (when (= :stop reason) (is (= :stopped (transport/stop! srv))))
                  (is (= true (deref (:closed peer) 2000 :timeout)))
                  (writer-stopped! peer)
                  (is (transport/wait-empty! srv 2000))
                  (is (nil? (transport/read-line! (.getInputStream socket)))))))
            (finally (.countDown gate) (transport/stop! srv))))))))
