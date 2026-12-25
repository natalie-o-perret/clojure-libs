(ns clojure-libs.data.anonymize
  (:refer-clojure :exclude [random-uuid])
  (:require [clojure.string :as str]
            [clojure-libs.data :as data]
            [clojure-libs.data.internal :as internal])
  (:import [java.math BigDecimal BigInteger]
           [java.security SecureRandom]
           [java.util UUID]))

(def ^:private uuid-pattern #"(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
(def ^:private hex-pattern #"(?i)^[0-9a-f]{16,}$")

(defn identifier-name? [name]
  (let [name (internal/key-string name)
        lower (str/lower-case name)]
    (boolean
     (some (fn [suffix]
             (when (str/ends-with? lower suffix)
               (let [start (- (count name) (count suffix))]
                 (or (zero? start)
                     (not (Character/isLetterOrDigit (.codePointBefore name start)))
                     (Character/isUpperCase (.codePointAt name start))))))
           ["id" "ids" "uuid" "uuids" "identifier" "identifiers"]))))

(defn- random-like [^SecureRandom random ^String original]
  (apply str
         (for [cp (.toArray (.codePoints original))]
           (if-let [alphabet (cond
                               (Character/isLowerCase cp) "abcdefghijklmnopqrstuvwxyz"
                               (Character/isUpperCase cp) "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                               (Character/isDigit cp) "0123456789")]
             (.charAt ^String alphabet (.nextInt random (count alphabet)))
             (String. (Character/toChars cp))))))

(defn- random-uuid [^SecureRandom random original]
  (let [bytes (byte-array 16)]
    (.nextBytes random bytes)
    (aset-byte bytes 6 (unchecked-byte (bit-or 0x40 (bit-and 0x0f (aget bytes 6)))))
    (aset-byte bytes 8 (unchecked-byte (bit-or 0x80 (bit-and 0x3f (aget bytes 8)))))
    (let [buffer (java.nio.ByteBuffer/wrap bytes)
          result (str (UUID. (.getLong buffer) (.getLong buffer)))]
      (if (= original (str/upper-case original)) (str/upper-case result) result))))

(defn- random-hex [^SecureRandom random original]
  (apply str (for [ch original
                   :let [digit (.charAt "0123456789abcdef" (.nextInt random 16))]]
               (if (<= (int \A) (int ch) (int \F)) (Character/toUpperCase digit) digit))))

(defn- random-decimal [^SecureRandom random original]
  (let [negative? (str/starts-with? original "-")
        digits (if negative? (subs original 1) original)]
    (str (when negative? "-")
         (apply str (for [i (range (count digits))]
                      (if (and (zero? i) (or negative? (> (count digits) 1)))
                        (inc (.nextInt random 9))
                        (.nextInt random 10)))))))

(defn- integral-text [value]
  (cond
    (integer? value) (str value)
    (decimal? value) (let [v (.stripTrailingZeros ^BigDecimal value)]
                       (when (<= (.scale v) 0)
                         (if (neg? (.scale ^BigDecimal value))
                           (str (.unscaledValue ^BigDecimal value))
                           (.toPlainString v))))
    (and (float? value) (Double/isFinite (double value))
         (== (double value) (Math/rint (double value))))
    (.toPlainString (.stripTrailingZeros (BigDecimal/valueOf (double value))))))

(defn- parse-number [original text]
  (condp instance? original
    Byte (Byte/valueOf ^String text)
    Short (Short/valueOf ^String text)
    Integer (Integer/valueOf ^String text)
    Long (Long/valueOf ^String text)
    BigInteger (BigInteger. ^String text)
    clojure.lang.BigInt (bigint text)
    BigDecimal (if (neg? (.scale ^BigDecimal original))
                 (BigDecimal. (BigInteger. ^String text) (.scale ^BigDecimal original))
                 (.setScale (BigDecimal. ^String text) (.scale ^BigDecimal original)))
    Float (let [v (Float/valueOf ^String text)]
            (when-not (Float/isFinite v) (throw (NumberFormatException. "Out of range"))) v)
    Double (let [v (Double/valueOf ^String text)]
             (when-not (Double/isFinite v) (throw (NumberFormatException. "Out of range"))) v)))

(defn- decimal-digits [^BigDecimal value]
  (if (zero? value) 1 (- (.precision value) (.scale value))))

(defn- restore-decimal [^BigDecimal original ^BigDecimal replacement]
  (let [restored (try (.setScale replacement (.scale original))
                      (catch ArithmeticException cause
                        (throw (ex-info "Incompatible decimal identifier scale" {} cause))))]
    (when-not (= (decimal-digits original) (decimal-digits restored))
      (throw (ex-info "Incompatible decimal identifier shape" {})))
    restored))

(defn identifiers
  "Copy maps and vectors, anonymising identifier names, UUIDs and long hex strings.
  Equal typed values share replacements for this call. This is not full redaction."
  [value]
  (let [random (SecureRandom.)
        replacements (atom {})
        used (atom #{})]
    (letfn [(mapped [original generate]
              (let [key [(class original) original]]
                (if-let [entry (find @replacements key)]
                  (val entry)
                  (loop [attempt 0]
                    (when (= attempt 1024)
                      (throw (ex-info "Identifier replacement space exhausted or collision" {})))
                    (let [candidate (try (generate) (catch NumberFormatException _ ::retry))
                          target [(class original) candidate]]
                      (if (or (= candidate ::retry) (= candidate original) (contains? @used target)
                              (and (decimal? original) (zero? candidate) (> (decimal-digits original) 1))
                              (and (number? original) (neg? original) (not (neg? candidate))))
                        (recur (inc attempt))
                        (do (swap! replacements assoc key candidate)
                            (swap! used conj target)
                            candidate)))))))
            (anonymous-string [s force?]
              (cond
                (empty? s) s
                (re-matches uuid-pattern s) (mapped s #(random-uuid random s))
                (re-matches hex-pattern s) (mapped s #(random-hex random s))
                (and force? (some #(Character/isLetterOrDigit (int %)) (.toArray (.codePoints ^String s))))
                (mapped s #(random-like random s))
                :else s))
            (step [path value]
              (let [name (last (filter #(or (string? %) (keyword? %)) path))
                    force? (and name (identifier-name? name))]
                (cond
                  (map? value)
                  (reduce (fn [out key]
                            (let [replacement (if (string? key) (anonymous-string key false) key)]
                              (when (contains? out replacement)
                                (throw (ex-info "Anonymised object key collision" {:key key})))
                              (assoc out replacement (get value key))))
                          {} (data/sorted-keys value))
                  (string? value) (anonymous-string value force?)
                  (and force? (number? value))
                  (let [shape (if (and (decimal? value) (not (zero? value)))
                                (.stripTrailingZeros ^BigDecimal value) value)]
                    (if-let [original (integral-text shape)]
                      (let [_ (when (and (decimal? value) (> (.scale ^BigDecimal value) 1000))
                                (throw (ex-info "Decimal identifier scale exceeds 1000" {})))
                            replacement (mapped value #(parse-number shape (random-decimal random original)))]
                        (if (decimal? value)
                          (restore-decimal value replacement)
                          replacement))
                      value))
                  :else value)))]
      (data/transform value step))))
