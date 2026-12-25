(ns clojure-libs.protocols.torrent.wire-test
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.bitfield :as bitfield]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.peer :as peer]
            [clojure-libs.protocols.torrent.piece :as piece]
            [clojure.test :refer [deftest is]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.net InetSocketAddress ServerSocket Socket]
           [java.util Arrays]))

(deftest bitfields
  (doseq [[n size] [[0 0] [1 1] [8 1] [9 2] [17 3] [100 13]]]
    (let [bits (bitfield/create n)]
      (is (= size (alength ^bytes bits)))
      (is (= bits (bitfield/validate bits n)))))
  (let [bits (bitfield/create 9)]
    (doseq [i [-1 0 7 8 16]] (bitfield/set! bits i))
    (is (= [129 128] (mapv #(bit-and 255 %) bits)))
    (is (= 3 (bitfield/count bits)))
    (is (every? #(bitfield/has? bits %) [0 7 8]))
    (is (not-any? #(bitfield/has? bits %) [-1 1 16]))
    (is (= bits (bitfield/validate bits 9)))
    (is (thrown? Exception (bitfield/validate bits 8))))
  (is (thrown? Exception (bitfield/validate (byte-array [1]) 1)))
  (is (thrown? Exception (bitfield/create -1))))

(defn roundtrip [message]
  (let [out (ByteArrayOutputStream.)]
    (peer/write-message out message)
    [(.toByteArray out) (peer/read-message (ByteArrayInputStream. (.toByteArray out)))]))

(deftest message-framing
  (doseq [message [nil {:id :choke} {:id :unchoke} {:id :interested} {:id :not-interested}
                   {:id :bitfield :payload (byte-array [(unchecked-byte 255)])}
                   {:id :have :payload (peer/format-have 4294967295)}
                   {:id :request :payload (peer/format-request 3 16384 16384)}
                   {:id :cancel :payload (peer/format-request 3 16384 7)}
                   {:id :piece :payload (peer/format-piece 3 0 (b/bytes "abc"))}]]
    (let [[_ decoded] (roundtrip message)]
      (is (= (:id message) (:id decoded)))
      (is (= (seq (or (:payload message) (byte-array 0))) (seq (:payload decoded))))))
  (let [[encoded decoded] (roundtrip {:id :request :payload (peer/format-request 5 16384 7)})]
    (is (= 17 (alength ^bytes encoded)))
    (is (= [0 0 0 13 6] (vec (take 5 encoded))))
    (is (= {:index 5 :begin 16384 :length 7} (peer/parse-request (:payload decoded)))))
  (let [[encoded decoded] (roundtrip {:id :piece :payload (peer/format-piece 3 32768 (byte-array [1 2 3 4]))})]
    (is (= 17 (alength ^bytes encoded)))
    (is (= [0 0 0 13 7] (vec (take 5 encoded))))
    (is (= 3 (:index (peer/parse-piece (:payload decoded)))))
    (is (= 32768 (:begin (peer/parse-piece (:payload decoded))))))
  (is (= 4294967295 (peer/parse-have (peer/format-have 4294967295)))))

(deftest rejects-invalid-wire-sizes
  (doseq [data [[0 0 0 2 0 0] [0 0 0 1 99] [0 0 0 3 4 0 0] [0 0 0 2 6 0]
                [0 0 0 9 7 0 0 0 0 0 0 0 0] [0 0 0 4 5 1] [0 64 0 1] [255 255 255 255]]]
    (is (thrown? Exception (peer/read-message (ByteArrayInputStream. (byte-array (map unchecked-byte data)))))))
  (doseq [message [{:id :choke :payload (byte-array 1)} {:id :unknown} {:id :have :payload (byte-array 3)}
                   {:id :bitfield :payload (byte-array peer/max-message-size)}]]
    (is (thrown? Exception (peer/write-message (ByteArrayOutputStream.) message))))
  (doseq [[index begin length] [[-1 0 1] [4294967296 0 1] [0 -1 1] [0 0 0] [0 0 16385] [0 4294967295 2]]]
    (is (thrown? Exception (peer/format-request index begin length))))
  (is (thrown? Exception (peer/parse-piece (byte-array 8))))
  (is (thrown? Exception (peer/parse-have (byte-array 5)))))

(deftest handshake
  (let [hash (metainfo/sha1 (b/bytes "hash")) id (byte-array (range 20))
        encoded (peer/handshake-bytes hash id)]
    (is (= 68 (alength ^bytes encoded)))
    (is (= [19 66 105 116] (vec (take 4 encoded))))
    (is (Arrays/equals id (:peer-id (peer/read-handshake (ByteArrayInputStream. encoded) hash))))
    (is (thrown? Exception (peer/read-handshake (ByteArrayInputStream. encoded) (byte-array 20))))
    (doseq [offset [0 1 28]]
      (let [bad (aclone ^bytes encoded)]
        (aset-byte bad offset (byte 0))
        (is (thrown? Exception (peer/read-handshake (ByteArrayInputStream. bad) hash)))))
    (is (thrown? Exception (peer/read-handshake (ByteArrayInputStream. (byte-array 67)) hash))))
  (with-open [server (doto (ServerSocket.) (.bind (InetSocketAddress. "127.0.0.1" 0)))
              client (Socket. "127.0.0.1" (.getLocalPort server))
              remote (.accept server)]
    (let [hash (byte-array 20) a (byte-array (repeat 20 1)) c (byte-array (repeat 20 2))
          other (future (peer/handshake remote hash c))]
      (is (Arrays/equals c (:peer-id (peer/handshake client hash a))))
      (is (Arrays/equals a (:peer-id (deref other 5000 nil)))))))

(deftest piece-assembly
  (let [data (byte-array (map unchecked-byte (take (+ 16384 7) (cycle (range 256)))))
        state (piece/create 3 (metainfo/sha1 data) (alength data))
        first-block (Arrays/copyOfRange data 0 16384)
        last-block (Arrays/copyOfRange data 16384 (alength data))]
    (is (not (piece/complete? state)))
    (is (thrown? Exception (piece/verified-data state)))
    (is (= {:index 3 :begin 0 :length 16384} (piece/next-request! state)))
    (is (= {:index 3 :begin 16384 :length 7} (piece/next-request! state)))
    (is (nil? (piece/next-request! state)))
    (piece/reset-requests! state)
    (is (= 0 (:begin (piece/next-request! state))))
    (piece/store! state 0 first-block)
    (piece/store! state 0 first-block)
    (is (not (piece/complete? state)))
    (doseq [[begin block] [[1 first-block] [-1 first-block] [16384 first-block] [0 last-block]]]
      (is (thrown? Exception (piece/store! state begin block))))
    (piece/store! state 16384 last-block)
    (is (piece/complete? state))
    (is (Arrays/equals data (piece/verified-data state))))
  (let [state (piece/create 0 (byte-array 20) 3)]
    (piece/store! state 0 (b/bytes "bad"))
    (is (thrown? Exception (piece/verified-data state)))))
