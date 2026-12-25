(ns clojure-libs.protocols.irc.transfer-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.irc.cli :as cli]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.dcc :as dcc]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport]
            [clojure-libs.protocols.irc.xdcc :as xdcc])
  (:import [java.io DataOutputStream]
           [java.net InetAddress ServerSocket Socket]
           [java.nio.file Files OpenOption Path]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays]))

(defn- directory! [^Path parent name]
  (Files/createDirectory (.resolve parent ^String name) (make-array FileAttribute 0)))
(defn- write! [^Path path bytes] (Files/write path ^bytes bytes (make-array OpenOption 0)))

(deftest source-dcc-and-xdcc-regressions
  (doseq [[command args] [["DCC" "SEND file.txt 2130706433 1234 1000"] ["ACTION" "waves"] ["VERSION" ""]]]
    (is (= {:command command :args args} (dcc/decode-ctcp (dcc/encode-ctcp command args)))))
  (is (nil? (dcc/decode-ctcp "no delimiters")))
  (let [offer (dcc/parse-send "file.txt 3232235777 1234 102400")]
    (is (= "192.168.1.1" (.getHostAddress ^InetAddress (:address offer))))
    (is (= 1234 (:port offer)))
    (is (= 102400 (:size offer)))
    (is (= offer (dcc/parse-send (dcc/format-send offer)))))
  (let [offer (dcc/parse-send "file.mkv 2130706433 0 500000 42")]
    (is (:passive? offer))
    (is (= 42 (:token offer))))
  (let [offer (dcc/parse-send "SEND \"file with spaces.txt\" 127.0.0.1 5555 10")]
    (is (= "file with spaces.txt" (:filename offer)))
    (is (= offer (dcc/parse-send (dcc/format-send offer)))))
  (doseq [wire ["RESUME \"a b.txt\" 1234 50" "ACCEPT a.txt 0 12 99"]]
    (is (= wire (dcc/format-resume (dcc/parse-resume wire)))))
  (doseq [wire ["../escape 2130706433 1 1" "bad\\path 2130706433 1 1" "file host.test 1 1"
                "file 4294967296 1 1" "file 127.0.0.999 1 1" "file 1 65536 1" "file 1 1 -1"
                "file 1 1 nope" "file 1 0 1" "file 1 1 1 bad" "file 1 1 1 1 extra"]]
    (is (thrown? Exception (dcc/parse-send wire)) wire))
  (doseq [ip ["127.0.0.1" "10.0.0.1" "192.168.1.1" "169.254.0.1" "100.64.0.1" "224.0.0.1" "0.0.0.0"]]
    (is (not (dcc/public-address? (InetAddress/getByName ip)))))
  (is (dcc/public-address? (InetAddress/getByName "8.8.8.8")))
  (let [pack (xdcc/parse-list-notice " #3  12x  [45.6M]  some.movie.2024.mkv")]
    (is (= 3 (:number pack)))
    (is (= 12 (:gets pack)))
    (is (= "some.movie.2024.mkv" (:filename pack)))
    (is (= 47815065 (:size pack))))
  (is (nil? (xdcc/parse-list-notice "Total offered: 100 packs, 2.3 GB")))
  (doseq [[size formatted] [[1024 "1.0K"] [1048576 "1.0M"] [1073741824 "1.0G"] [512 "512B"] [-1 "???"]]]
    (is (= formatted (xdcc/format-size size))))
  (is (= -1 (xdcc/parse-size "NaN")))
  (is (= -1 (xdcc/parse-size "1e300"))))

(deftest active-transfers-acks-empty-files-and-explicit-resume
  (let [dir (support/temp-dir)]
    (try
      (doseq [[size offset unknown?] [[0 0 false] [10 0 false] [32768 0 false] [100000 0 false]
                                      [100000 30000 false] [2000 0 true]]]
        (let [name (str "file-" size "-" offset "-" unknown? ".bin")
              source (.resolve dir name) dest (directory! dir (str "dest-" name))
              bytes (byte-array (map #(unchecked-byte (mod % 251)) (range size)))
              _ (write! source bytes)
              _ (when (pos? offset) (write! (.resolve dest name) (Arrays/copyOf bytes offset)))
              sender (dcc/send! (str source) {:timeout-ms 3000 :offset offset})
              receiver (dcc/receive! (cond-> (:offer sender) unknown? (assoc :size -1)) (str dest)
                                     {:timeout-ms 3000 :offset offset :allow-address? #(.isLoopbackAddress ^InetAddress %)})]
          (try
            (is (= :completed (:status (dcc/await! receiver 5000))))
            (is (= :completed (:status (dcc/await! sender 5000))))
            (is (= size (:transferred @(:state receiver))))
            (is (Arrays/equals bytes (Files/readAllBytes (.resolve dest name))))
            (finally (dcc/cancel! sender) (dcc/cancel! receiver)))))
      (finally (support/delete-temp! dir)))))

(deftest transfer-policies-failures-and-cancellation
  (let [dir (support/temp-dir)]
    (try
      (let [file (.resolve dir "one.txt") dest (directory! dir "dest")
            _ (write! file (.getBytes "original" java.nio.charset.StandardCharsets/UTF_8))
            sender (dcc/send! (str file) {:timeout-ms 1000})]
        (try
          (is (thrown? Exception (dcc/receive! (:offer sender) (str dest) {})))
          (is (thrown? Exception (dcc/receive! (:offer sender) (str dest) {:allow-address? (constantly true) :max-bytes 1})))
          (write! (.resolve dest "one.txt") (.getBytes "keep-me" java.nio.charset.StandardCharsets/UTF_8))
          (is (thrown? java.nio.file.FileAlreadyExistsException
                       (dcc/receive! (:offer sender) (str dest) {:allow-address? (constantly true)})))
          (is (= "keep-me" (slurp (str (.resolve dest "one.txt")))))
          (is (thrown? Exception
                       (dcc/receive! (:offer sender) (str dest) {:offset 1 :allow-address? (constantly true)})))
          (dcc/cancel! sender)
          (is (thrown? Exception (dcc/await! sender 2000)))
          (is (= :cancelled (:status @(:state sender))))
          (finally (dcc/cancel! sender))))
      (let [listener (ServerSocket. 0 10 (InetAddress/getLoopbackAddress))
            _ (transport/thread! "dcc-truncated-fixture" #(with-open [socket (.accept listener)]
                                                            (.write (.getOutputStream socket) (byte-array [1 2 3]))))
            offer {:filename "truncated.bin" :address (InetAddress/getLoopbackAddress) :port (.getLocalPort listener) :size 10}
            receiver (dcc/receive! offer (str dir) {:timeout-ms 1000 :allow-address? (constantly true)})]
        (try
          (is (thrown? Exception (dcc/await! receiver 2000)))
          (is (= :failed (:status @(:state receiver))))
          (finally (dcc/cancel! receiver) (.close listener))))
      (let [source (.resolve dir "ack.bin") _ (write! source (byte-array 100))
            sender (dcc/send! (str source) {:timeout-ms 1000})]
        (try
          (with-open [socket (Socket. "127.0.0.1" (get-in sender [:offer :port]))]
            (.setSoTimeout socket 1000)
            (is (= 100 (alength (.readNBytes (.getInputStream socket) 100))))
            (.writeInt (DataOutputStream. (.getOutputStream socket)) 101)
            (is (thrown? Exception (dcc/await! sender 2000))))
          (finally (dcc/cancel! sender))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"DCC negotiation requires"
                            (dcc/receive! (dcc/parse-send "file.bin 2130706433 0 100 42") (str dir)
                                          {:allow-address? (constantly true)})))
      (finally (support/delete-temp! dir)))))

(deftest xdcc-serving-slots-and-ircx-download-entry-point
  (let [dir (support/temp-dir) srv (server/start! {})
        bot (xdcc/bot {:bind "127.0.0.1" :timeout-ms 3000} 1)
        bot-client (client/start! {:port (:port srv) :nick "packbot"})]
    (try
      (let [source (.resolve dir "pack.txt") dest (directory! dir "downloads")
            _ (write! source (.getBytes "test pack contents" java.nio.charset.StandardCharsets/UTF_8))]
        (xdcc/add-pack! bot 1 (str source))
        (is (= "pack.txt" (:filename (xdcc/parse-list-notice (second (xdcc/list-lines bot))))))
        (let [pending (xdcc/request-pack! bot 1)]
          (try
            (is (thrown? Exception (xdcc/request-pack! bot 1)))
            (finally (dcc/cancel! pending))))
        (client/await-ready! bot-client)
        (client/on! bot-client "PRIVMSG"
                    (fn [c msg]
                      (when-let [responses (xdcc/handle-request! bot (get-in msg [:prefix :nick]) (message/trailing msg))]
                        (doseq [response responses] (client/send! c response)))))
        (let [result (cli/download! {:client {:port (:port srv) :nick "downloader"}
                                     :xdcc {:bot "packbot" :pack 1 :dest (str dest) :timeout-ms 5000 :allow-private-dcc? true}})]
          (is (= :completed (:status result)))
          (is (= "test pack contents" (slurp (str (.resolve dest "pack.txt"))))))
        (let [packs (cli/download! {:client {:port (:port srv) :nick "lister"}
                                    :xdcc {:bot "packbot" :list? true :timeout-ms 500}})]
          (is (= [1] (mapv :number packs))))
        (is (nil? (:callback-error @(:state bot-client))))
        (is (thrown? Exception (xdcc/request-pack! bot 999))))
      (finally
        (client/close! bot-client) (xdcc/close! bot) (server/stop! srv) (support/delete-temp! dir)))))
