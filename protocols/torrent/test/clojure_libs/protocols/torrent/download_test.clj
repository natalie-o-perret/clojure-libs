(ns ^{:clj-kondo/config '{:lint-as {clojure-libs.protocols.torrent.fixture/with-fixture clojure.core/let}}}
 clojure-libs.protocols.torrent.download-test
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.cli :as cli]
            [clojure-libs.protocols.torrent.download :as download]
            [clojure-libs.protocols.torrent.fixture :as fixture]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.output :as output]
            [clojure-libs.protocols.torrent.peer :as peer]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files LinkOption OpenOption Path]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays]
           [java.util.concurrent TimeUnit]))

(defn temporary-directory []
  (Files/createTempDirectory "torrent-test-" (make-array FileAttribute 0)))

(defn remove-tree! [^Path p]
  (with-open [paths (Files/walk p (make-array java.nio.file.FileVisitOption 0))]
    (doseq [entry (reverse (sort-by #(.getNameCount ^Path %) (iterator-seq (.iterator paths))))]
      (Files/delete ^Path entry))))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-directory [[binding expression] & body]
  `(let [~binding ~expression]
     (try ~@body (finally (remove-tree! ~binding)))))

(defn write! [^Path p data]
  (Files/write p (b/bytes data) (make-array OpenOption 0)))
(defn exists? [^Path p] (Files/exists p (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn payload ^bytes [] (byte-array (map unchecked-byte (take 90001 (cycle (range 256))))))

(deftest loopback-download-and-events
  (fixture/with-fixture [service [(payload) {}]]
    (let [destination (byte-array (alength ^bytes (:data service)))
          writes (atom [])
          result (download/download! (:meta service)
                                     (fn [^bytes data offset]
                                       (swap! writes conj [offset (alength data)])
                                       (System/arraycopy data 0 destination offset (alength data)))
                                     {:timeout-ms 2000})]
      (is (Arrays/equals destination (:data service)))
      (is (= {:bytes 90001 :pieces 3} result))
      (is (= [[0 32768] [32768 32768] [65536 24465]] @writes))
      (is (= 6 (count @(:requests service))))
      (is (some #(str/includes? % "event=started") @(:queries service)))
      (is (some #(str/includes? % "event=completed") @(:queries service)))
      (is (empty? @(:errors service))))))

(deftest single-and-multifile-output
  (with-directory [directory (temporary-directory)]
    (fixture/with-fixture [service [(payload) {}]]
      (let [destination (.resolve directory "single")
            result (output/download! (:meta service) destination {:timeout-ms 2000})]
        (is (= 90001 (:bytes result)))
        (is (Arrays/equals (:data service) (Files/readAllBytes destination)))
        (is (not (exists? (.resolve directory "single.part"))))))
    (fixture/with-fixture [service [(payload)
                                    {:name "bundle" :files [{:path ["a"] :length 3}
                                                            {:path ["empty"] :length 0}
                                                            {:path ["sub" "b"] :length 89998}]}]]
      (let [destination (.resolve directory "multi")]
        (output/download! (:meta service) destination {:timeout-ms 2000})
        (is (= [0 1 2] (vec (Files/readAllBytes (.resolve destination "a")))))
        (is (= 0 (Files/size (.resolve destination "empty"))))
        (is (Arrays/equals (Arrays/copyOfRange ^bytes (:data service) 3 90001)
                           (Files/readAllBytes (.resolve destination "sub/b"))))
        (is (not (exists? (.resolve directory "multi.part"))))))))

(deftest empty-and-many-files
  (with-directory [directory (temporary-directory)]
    (let [meta (metainfo/decode (fixture/torrent-bytes (byte-array 0) "" {}))
          destination (.resolve directory "empty")]
      (is (= 0 (:bytes (output/download! meta destination))))
      (is (= 0 (Files/size destination))))
    (let [meta (metainfo/decode
                (fixture/torrent-bytes (byte-array 0) ""
                                       {:files (mapv (fn [n] {:path [(str "file-" n)] :length 0}) (range 128))}))
          destination (.resolve directory "many")]
      (output/download! meta destination)
      (with-open [files (Files/list destination)] (is (= 128 (.count files)))))))

(deftest tampered-piece-never-reaches-output
  (with-directory [directory (temporary-directory)]
    (fixture/with-fixture [service [(payload) {:corrupt? true}]]
      (let [destination (.resolve directory "bad") writes (atom 0)]
        (is (thrown? Exception (download/download! (:meta service) (fn [_ _] (swap! writes inc)) {:timeout-ms 2000})))
        (is (zero? @writes))
        (is (thrown? Exception (output/download! (:meta service) destination {:timeout-ms 2000})))
        (is (not (exists? destination)))
        (is (not (exists? (.resolve directory "bad.part"))))
        (is (some #(str/includes? % "event=stopped") @(:queries service)))))))

(deftest rechecks-stored-hashes-before-publication
  (with-directory [directory (temporary-directory)]
    (let [destination (.resolve directory "changed")
          temporary (.resolve directory "changed.part")]
      (fixture/with-fixture [service ["verified"
                                      {:on-announce (fn [query]
                                                      (when (str/includes? query "event=completed")
                                                        (write! temporary "tampered")))}]]
        (is (thrown-with-msg? Exception #"Stored piece hash mismatch"
                              (output/download! (:meta service) destination {:timeout-ms 2000})))
        (is (not (exists? destination)))
        (is (not (exists? temporary)))))))

(deftest no-peers-cancellation-and-writer-errors
  (with-directory [directory (temporary-directory)]
    (fixture/with-fixture [service ["data" {:no-peers? true}]]
      (is (thrown? Exception (output/download! (:meta service) (.resolve directory "none") {:timeout-ms 1000})))
      (is (not (exists? (.resolve directory "none.part"))))
      (is (some #(str/includes? % "event=stopped") @(:queries service))))
    (fixture/with-fixture [service ["data" {}]]
      (is (thrown-with-msg? Exception #"cancelled"
                            (download/download! (:meta service) (fn [_ _]) {:cancelled? (constantly true)})))
      (is (empty? @(:queries service)))
      (is (thrown-with-msg? Exception #"disk full"
                            (download/download! (:meta service) (fn [_ _] (throw (ex-info "disk full" {})))
                                                {:timeout-ms 1000}))))))

(deftest keepalives-do-not-extend-progress-deadline
  (fixture/with-fixture [service ["data"
                                  {:peer-handler
                                   (fn [socket meta _]
                                     (peer/handshake socket (:info-hash meta) (byte-array 20))
                                     (peer/read-message (.getInputStream ^java.net.Socket socket))
                                     (dotimes [_ 100]
                                       (peer/write-message (.getOutputStream ^java.net.Socket socket) nil)
                                       (Thread/sleep 15)))}]]
    (let [start (System/nanoTime)]
      (is (thrown? Exception (download/download! (:meta service) (fn [_ _]) {:timeout-ms 100})))
      (is (< (/ (- (System/nanoTime) start) 1000000) 1500)))))

(deftest pipeline-retries-after-choke-and-accepts-out-of-order-blocks
  (let [seen (atom [])
        data (payload)]
    (fixture/with-fixture
      [service [data
                {:piece-length (alength data)
                 :peer-handler
                 (fn [socket meta data]
                   (peer/handshake socket (:info-hash meta) (byte-array 20))
                   (let [input (.getInputStream ^java.net.Socket socket)
                         out (.getOutputStream ^java.net.Socket socket)
                         request! (fn []
                                    (let [request (peer/parse-request (:payload (peer/read-message input)))]
                                      (swap! seen conj request)
                                      request))
                         reply! (fn [{:keys [index begin length]}]
                                  (peer/write-message out
                                                      {:id :piece :payload (peer/format-piece index begin
                                                                                              (Arrays/copyOfRange ^bytes data (int begin) (int (+ begin length))))}))]
                     (peer/read-message input)
                     (peer/write-message out {:id :bitfield :payload (byte-array [(unchecked-byte 128)])})
                     (peer/write-message out {:id :unchoke})
                     (let [initial (vec (repeatedly 5 request!))]
                       (peer/write-message out {:id :choke})
                       (peer/write-message out {:id :unchoke})
                       (let [retried (vec (repeatedly 5 request!))]
                         (when-not (= initial retried) (b/fail "Choked requests were not retried"))
                         (doseq [request (reverse retried)] (reply! request))
                         (reply! (request!))))))}]]
      (let [downloaded (byte-array (alength data))]
        (download/download! (:meta service)
                            (fn [^bytes block offset] (System/arraycopy block 0 downloaded offset (alength block)))
                            {:timeout-ms 2000})
        (is (Arrays/equals data downloaded))
        (is (= 11 (count @seen)))
        (is (= (take 5 @seen) (take 5 (drop 5 @seen))))
        (is (empty? @(:errors service)))))))

(deftest trickled-frame-does-not-extend-progress-deadline
  (fixture/with-fixture
    [service ["payload"
              {:peer-handler
               (fn [socket meta _]
                 (peer/handshake socket (:info-hash meta) (byte-array 20))
                 (peer/read-message (.getInputStream ^java.net.Socket socket))
                 (let [out (.getOutputStream ^java.net.Socket socket)]
                   (doseq [octet [0 0 0 2 5 128]]
                     (.write out (int octet))
                     (.flush out)
                     (Thread/sleep 40))))}]]
    (let [start (System/nanoTime)]
      (is (thrown? Exception (download/download! (:meta service) (fn [_ _]) {:timeout-ms 100})))
      (is (< (/ (- (System/nanoTime) start) 1000000) 1500)))))

(deftest cli-info-download-and-usage
  (with-directory [directory (temporary-directory)]
    (fixture/with-fixture [service ["cli verified data" {}]]
      (let [torrent (.resolve directory "input.torrent") destination (.resolve directory "output")]
        (write! torrent (:torrent-bytes service))
        (let [result (fixture/cli! "info" (str torrent))]
          (is (= 0 (:status result)))
          (is (str/includes? (:output result) "Name:"))
          (is (str/includes? (:output result) (metainfo/hash-string (:info-hash (:meta service))))))
        (let [result (fixture/cli! "download" "-o" (str destination) (str torrent))]
          (is (= 0 (:status result)))
          (is (str/includes? (:output result) "Downloaded payload.bin"))
          (is (= "cli verified data" (String. (Files/readAllBytes destination) "UTF-8")))))))
  (let [result (fixture/cli! "unknown")]
    (is (= 1 (:status result)))
    (is (str/includes? (:output result) "usage:")))
  (doseq [args [[] ["unknown"] ["info"] ["info" "a" "b"] ["download"] ["download" "-bad"]
                ["download" "-o" "a"] ["download" "-o" "a" "b" "c"]]]
    (is (thrown? Exception (cli/run args)))))

(deftest cli-termination-cleans-unverified-output
  (with-directory [directory (temporary-directory)]
    (fixture/with-fixture
      [service ["payload"
                {:peer-handler (fn [socket meta _]
                                 (peer/handshake socket (:info-hash meta) (byte-array 20))
                                 (peer/read-message (.getInputStream ^java.net.Socket socket))
                                 (Thread/sleep 10000))}]]
      (let [torrent (.resolve directory "input.torrent")
            destination (.resolve directory "output")
            temporary (.resolve directory "output.part")
            _ (write! torrent (:torrent-bytes service))
            process (fixture/start-cli! "download" "-o" (str destination) (str torrent))]
        (try
          (loop [remaining 200]
            (when (and (pos? remaining) (.isAlive process)
                       (not (and (exists? temporary) (seq @(:queries service)))))
              (Thread/sleep 50)
              (recur (dec remaining))))
          (is (exists? temporary))
          (is (seq @(:queries service)))
          (.destroy process)
          (is (.waitFor process 5 TimeUnit/SECONDS))
          (is (not (exists? destination)))
          (is (not (exists? temporary)))
          (finally (when (.isAlive process) (.destroyForcibly process))))))))

(deftest cli-termination-during-store-acquisition-cleans-owned-files
  (with-directory [directory (temporary-directory)]
    (let [torrent (.resolve directory "input.torrent")
          destination (.resolve directory "output")
          temporary (.resolve directory "output.part")
          ready (.resolve directory "ready")
          _ (write! torrent (fixture/torrent-bytes (byte-array 0) ""
                                                   {:files [{:path ["one"] :length 0}
                                                            {:path ["two"] :length 0}]}))
          process (fixture/start-process! "-M:demo" "--pause-staging" (str torrent) (str destination) (str ready))]
      (try
        (loop [remaining 200]
          (when (and (pos? remaining) (.isAlive process) (not (exists? ready)))
            (Thread/sleep 50)
            (recur (dec remaining))))
        (is (exists? ready))
        (is (exists? (.resolve temporary "one")))
        (is (exists? (.resolve temporary "two")))
        (.destroy process)
        (is (.waitFor process 5 TimeUnit/SECONDS))
        (is (not (exists? destination)))
        (is (not (exists? temporary)))
        (finally (when (.isAlive process) (.destroyForcibly process)))))))
