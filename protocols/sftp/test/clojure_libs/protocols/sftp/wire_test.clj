(ns clojure-libs.protocols.sftp.wire-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.sftp.test-support :as support]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream EOFException]
           [java.nio.charset CharacterCodingException]))

(deftest v3-values-and-integers
  (is (= [16 17 18 19 20] (map wire/types [:realpath :stat :rename :readlink :symlink])))
  (is (= 8 (:times wire/attribute-flags)))
  (doseq [value [0 1 2147483648 4294967295]]
    (is (= value (wire/read-u32 (wire/reader (wire/encode #(wire/write-u32! % value)))))))
  (doseq [value [0 1 Long/MAX_VALUE 9223372036854775808N 18446744073709551615N]]
    (is (= value (wire/read-u64 (wire/reader (wire/encode #(wire/write-u64! % value)))))))
  (doseq [value [-1 4294967296N]]
    (is (thrown? clojure.lang.ExceptionInfo (wire/encode #(wire/write-u32! % value)))))
  (doseq [value [-1 18446744073709551616N]]
    (is (thrown? clojure.lang.ExceptionInfo (wire/encode #(wire/write-u64! % value)))))
  (let [next-id (wire/request-id-source)]
    (is (= (range 1 1001) (repeatedly 1000 next-id)))))

(deftest binary-strings-and-text
  (let [binary (byte-array (map unchecked-byte [0 255 128 195 40]))
        encoded (wire/encode #(wire/write-bytes! % binary))]
    (is (= (seq binary) (seq (wire/read-bytes (wire/reader encoded)))))
    (is (thrown? CharacterCodingException (wire/read-string (wire/reader encoded)))))
  (is (= "donn\u00e9es" (wire/read-string (wire/reader (wire/encode #(wire/write-string! % "donn\u00e9es"))))))
  (is (thrown? clojure.lang.ExceptionInfo
               (wire/read-bytes (wire/reader (byte-array [0 0 0 4 1 2])))))
  (is (thrown? clojure.lang.ExceptionInfo
               (wire/read-bytes (wire/reader (byte-array [-1 -1 -1 -1]))))))

(deftest bounded-frames-and-truncation
  (is (= [0 0 0 5 1 0 0 0 3]
         (vec (support/packet-bytes :init #(wire/write-u32! % 3)))))
  (is (nil? (wire/read-packet (ByteArrayInputStream. (byte-array 0)))))
  (let [frame (support/packet-bytes :data #(wire/write-bytes! % (byte-array [0 -1 -128])))
        packet (wire/read-packet (ByteArrayInputStream. frame))]
    (is (= 103 (:type packet)))
    (is (= [0 -1 -128] (vec (wire/read-bytes (wire/reader (:payload packet))))))
    (doseq [length (range 1 (alength frame))]
      (is (thrown? EOFException
                   (wire/read-packet (ByteArrayInputStream. (java.util.Arrays/copyOf frame length)))))))
  (doseq [header [(byte-array [0 0 0 0])
                  (byte-array [0 16 0 1])
                  (byte-array [-1 -1 -1 -1])]]
    (is (thrown? clojure.lang.ExceptionInfo (wire/read-packet (ByteArrayInputStream. header)))))
  (let [out (ByteArrayOutputStream.)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (wire/write-packet! out 1 (byte-array wire/max-packet-length))))
    (is (zero? (.size out)))))

(deftest attributes-preserve-zero-and-v3-time-order
  (let [attrs {:size 0 :uid 0 :gid 0 :permissions 0 :atime 1 :mtime 2}
        encoded (wire/encode #(wire/write-attrs! % attrs))]
    (is (= attrs (wire/read-attrs (wire/reader encoded))))
    (is (= 15 (wire/read-u32 (wire/reader encoded))))
    (is (= [0 0 0 1 0 0 0 2] (vec (take-last 8 encoded))))
    (doseq [length (range (alength encoded))]
      (is (thrown? Exception (wire/read-attrs (wire/reader (java.util.Arrays/copyOf encoded length)))))))
  (is (= {} (wire/read-attrs (wire/reader (wire/encode #(wire/write-attrs! % {}))))))
  (is (thrown? clojure.lang.ExceptionInfo (wire/encode #(wire/write-attrs! % {:mtime 1}))))
  (is (thrown? clojure.lang.ExceptionInfo (wire/encode #(wire/write-attrs! % {:uid 0}))))
  (is (thrown? clojure.lang.ExceptionInfo (wire/read-attrs (wire/reader (byte-array [0 0 0 16])))))
  (let [encoded (wire/encode #(wire/write-attrs! % {:extended [[(byte-array [-1]) (byte-array [0 -128])]]}))
        attrs (wire/read-attrs (wire/reader encoded))]
    (is (= [[[-1] [0 -128]]] (mapv #(mapv vec %) (:extended attrs)))))
  (is (thrown? clojure.lang.ExceptionInfo
               (wire/read-attrs (wire/reader (byte-array [-128 0 0 0 -1 -1 -1 -1]))))))

(deftest status-codec
  (let [input (wire/reader (wire/encode #(wire/write-status! % 42 :permission-denied "denied")))]
    (is (= 42 (wire/read-u32 input)))
    (is (= {:code 3 :message "denied" :language ""} (wire/read-status input)))
    (wire/finish! input))
  (is (thrown? clojure.lang.ExceptionInfo (wire/finish! (wire/reader (byte-array [1]))))))
