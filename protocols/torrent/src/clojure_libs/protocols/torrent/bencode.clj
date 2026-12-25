(ns clojure-libs.protocols.torrent.bencode
  (:refer-clojure :exclude [bytes key])
  (:import [java.io ByteArrayOutputStream InputStream OutputStream]
           [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.util Arrays]))

(def max-size (* 64 1024 1024))
(def max-depth 64)

(defn fail [message] (throw (ex-info message {})))
(defn byte-string? [x] (bytes? x))
(defn bytes ^bytes [x]
  (cond (bytes? x) x
        (string? x) (.getBytes ^String x StandardCharsets/UTF_8)
        :else (fail "Expected a byte array or UTF-8 string")))

(defn text [x]
  (when-not (bytes? x) (fail "Expected a byte string"))
  (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
                (ByteBuffer/wrap x))))

(defn key
  "Dictionary keys are immutable vectors of unsigned octets, not decoded text."
  [x]
  (if (and (vector? x) (every? #(and (integer? %) (<= 0 % 255)) x))
    x
    (mapv #(bit-and 255 %) (bytes x))))

(defn lookup [dictionary name] (get dictionary (key name)))

(defn compare-keys [a b]
  (loop [i 0]
    (cond (= i (min (count a) (count b))) (compare (count a) (count b))
          (= (nth a i) (nth b i)) (recur (inc i))
          :else (compare (nth a i) (nth b i)))))

(defn read-bounded ^bytes [source limit]
  (when-not (and (integer? limit) (<= 0 limit Integer/MAX_VALUE)) (fail "Invalid bencode size limit"))
  (if (instance? InputStream source)
    (let [out (ByteArrayOutputStream.)
          buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read ^InputStream source buffer 0 (int (min 8192 (inc (- limit total)))))]
          (cond (neg? n) (.toByteArray out)
                (> (+ total n) limit) (fail "Bencoded input exceeds size limit")
                :else (do (.write out buffer 0 n) (recur (+ total n)))))))
    (let [data (bytes source)]
      (when (> (alength data) limit) (fail "Bencoded input exceeds size limit"))
      data)))

(defn decode-document
  "Strictly decode one value and retain byte spans of top-level dictionary values."
  ([source] (decode-document source max-size))
  ([source limit]
   (let [data (read-bounded source limit)
         size (alength data)
         position (volatile! 0)
         spans (volatile! {})]
     (letfn [(peek-byte []
               (when (>= @position size) (fail "Truncated bencode"))
               (bit-and 255 (aget data @position)))
             (take-byte [] (let [b (peek-byte)] (vswap! position inc) b))
             (decimal [terminator pattern]
               (let [start @position]
                 (loop []
                   (when-not (= (peek-byte) terminator)
                     (when (> (- @position start) 20) (fail "Bencode number too long"))
                     (vswap! position inc)
                     (recur)))
                 (let [s (String. data start (- @position start) StandardCharsets/US_ASCII)]
                   (vswap! position inc)
                   (when-not (re-matches pattern s) (fail "Noncanonical bencode number"))
                   (try (Long/parseLong s)
                        (catch NumberFormatException _ (fail "Bencode number exceeds int64"))))))
             (string-value []
               (let [n (decimal 58 #"0|[1-9][0-9]*")
                     start @position]
                 (when (> n (- size start)) (fail "Truncated bencode string"))
                 (vswap! position + n)
                 (Arrays/copyOfRange data (int start) (int @position))))
             (value [depth]
               (when (> depth max-depth) (fail "Bencode nesting exceeds 64 levels"))
               (case (peek-byte)
                 105 (do (take-byte) (decimal 101 #"0|-?[1-9][0-9]*"))
                 108 (do (take-byte)
                         (loop [items []]
                           (if (= (peek-byte) 101)
                             (do (take-byte) items)
                             (recur (conj items (value (inc depth)))))))
                 100 (do (take-byte)
                         (loop [dictionary {} previous nil]
                           (if (= (peek-byte) 101)
                             (do (take-byte) dictionary)
                             (let [k (key (string-value))]
                               (when (and previous (not (neg? (compare-keys previous k))))
                                 (fail "Dictionary keys must be unique and in unsigned byte order"))
                               (let [start @position
                                     v (value (inc depth))]
                                 (when (zero? depth)
                                   (vswap! spans assoc k [start @position]))
                                 (recur (assoc dictionary k v) k))))))
                 (if (<= 48 (peek-byte) 57)
                   (string-value)
                   (fail "Invalid bencode prefix"))))]
       (let [decoded (value 0)]
         (when-not (= @position size) (fail "Trailing bencoded data"))
         {:value decoded :data data :spans @spans})))))

(defn decode [source] (:value (decode-document source)))

(defn encode
  "Encode integers, byte arrays, UTF-8 strings, sequential lists and dictionaries."
  (^bytes [v]
   (let [out (ByteArrayOutputStream.)]
     (encode out v)
     (.toByteArray out)))
  ([^OutputStream out v]
   (letfn [(ascii [s] (.write out (.getBytes ^String s StandardCharsets/US_ASCII)))
           (string-value [data]
             (ascii (str (alength ^bytes data) ":"))
             (.write out ^bytes data))
           (value [v depth]
             (when (> depth max-depth) (fail "Bencode nesting exceeds 64 levels"))
             (cond
               (integer? v)
               (do (when-not (<= Long/MIN_VALUE v Long/MAX_VALUE)
                     (fail "Bencode integer exceeds int64"))
                   (ascii (str "i" v "e")))
               (or (bytes? v) (string? v)) (string-value (bytes v))
               (map? v)
               (let [entries (sort #(compare-keys (first %1) (first %2))
                                   (map (fn [[k item]] [(key k) item]) v))]
                 (when (some (fn [[[a] [b]]] (= a b)) (partition 2 1 entries))
                   (fail "Duplicate encoded dictionary key"))
                 (ascii "d")
                 (doseq [[k item] entries]
                   (string-value (byte-array (map unchecked-byte k)))
                   (value item (inc depth)))
                 (ascii "e"))
               (sequential? v)
               (do (ascii "l") (doseq [item v] (value item (inc depth))) (ascii "e"))
               :else (fail "Unsupported bencode type")))]
     (value v 0))))
