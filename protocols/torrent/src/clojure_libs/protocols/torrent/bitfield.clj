(ns clojure-libs.protocols.torrent.bitfield
  (:refer-clojure :exclude [count])
  (:require [clojure-libs.protocols.torrent.bencode :as b]))

(defn create [n]
  (when-not (and (integer? n) (<= 0 n (* 8 Integer/MAX_VALUE)))
    (b/fail "Invalid piece count"))
  (byte-array (quot (+ n 7) 8)))

(defn has? [^bytes bits i]
  (and (<= 0 i) (< i (* 8 (alength bits)))
       (bit-test (bit-and 255 (aget bits (quot i 8))) (- 7 (mod i 8)))))

(defn set! [^bytes bits i]
  (when (and (<= 0 i) (< i (* 8 (alength bits))))
    (let [j (quot i 8)]
      (aset-byte bits j (unchecked-byte (bit-or (aget bits j) (bit-shift-left 1 (- 7 (mod i 8)))))))))

(defn count [^bytes bits]
  (reduce + (map #(Integer/bitCount (bit-and 255 %)) bits)))

(defn validate [^bytes bits n]
  (when-not (and (integer? n) (<= 0 n) (= (alength bits) (quot (+ n 7) 8)))
    (b/fail "Invalid bitfield length"))
  (when (and (pos? (mod n 8))
             (not (zero? (bit-and (aget bits (dec (alength bits)))
                                  (dec (bit-shift-left 1 (- 8 (mod n 8))))))))
    (b/fail "Nonzero spare bitfield bits"))
  bits)
