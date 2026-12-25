(ns clojure-libs.protocols.torrent.bencode-test
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.util Arrays]))

(deftest integers-and-canonical-values
  (doseq [[encoded expected] [["i0e" 0] ["i42e" 42] ["i-1e" -1]
                              ["i9223372036854775807e" Long/MAX_VALUE]
                              ["i-9223372036854775808e" Long/MIN_VALUE]]]
    (is (= expected (b/decode encoded))))
  (doseq [encoded ["0:" "4:spam" "le" "de" "l4:spami42ee" "d3:bar4:spam3:fooi42ee"]]
    (is (Arrays/equals (b/bytes encoded) (b/encode (b/decode encoded)))))
  (is (= 0 (alength ^bytes (b/decode "0:"))))
  (is (= "spam" (b/text (b/decode "4:spam"))))
  (is (= 42 (b/lookup (b/decode "d3:fooi42ee") "foo"))))

(deftest rejects-malformed-input
  (doseq [encoded ["" "x" "e" "ie" "i-0e" "i01e" "i-01e" "i+1e" "i 1e" "i1.0e" "ixe"
                   "i9223372036854775808e" "i-9223372036854775809e" "i1" "5:ab" "01:a" "-1:"
                   "999999999999999999999999:a" "999999999:a" "li1e" "d1:a" "di1ei2ee"
                   "d1:bi1e1:ai2ee" "d1:ai1e1:ai2ee" "i1ei2e" "de0:" "1:a\n"
                   (str (apply str (repeat 66 "l")) "0:" (apply str (repeat 66 "e")))]]
    (testing (pr-str encoded) (is (thrown? Exception (b/decode encoded)))))
  (is (thrown? Exception (b/encode 9223372036854775808N)))
  (is (thrown? Exception (b/encode nil)))
  (is (thrown? Exception (b/encode {"a" 1 [97] 2})))
  (is (thrown? Exception (b/read-bounded "" -1)))
  (is (thrown? Exception (b/read-bounded (ByteArrayInputStream. (b/bytes "12345")) 4))))

(deftest binary-values-and-unsigned-key-order
  (let [data (byte-array (map unchecked-byte (range 256)))
        value {"raw" data [255] (b/bytes "last") [0 255] 3 [1] 4 [0] 2}
        encoded (b/encode value)
        decoded (b/decode encoded)]
    (is (Arrays/equals data (b/lookup decoded "raw")))
    (is (= 3 (get decoded [0 255])))
    (is (= "last" (b/text (get decoded [255]))))
    (is (Arrays/equals encoded (b/encode decoded)))
    (is (= [[0] [0 255] [1] [114 97 119] [255]]
           (sort b/compare-keys (keys decoded)))))
  (let [out (ByteArrayOutputStream.)]
    (b/encode out {"\uD83D\uDE00" "unicode"})
    (is (= "unicode" (b/text (b/lookup (b/decode (.toByteArray out)) "\uD83D\uDE00")))))
  (is (thrown? Exception (b/text (byte-array [(unchecked-byte 255)])))))

(deftest deterministic-binary-roundtrips
  (let [random (java.util.Random. 42)]
    (doseq [n (range 100)]
      (let [data (byte-array n)]
        (.nextBytes random data)
        (is (Arrays/equals data (b/decode (b/encode data))))))))
