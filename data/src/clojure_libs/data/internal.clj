(ns clojure-libs.data.internal
  (:require [clojure-libs.data :as data])
  (:import [java.io InputStream InputStreamReader OutputStream Reader StringReader Writer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.util ArrayList LinkedHashMap Map]))

(def max-input-chars (* 8 1024 1024))
(def eof ::eof)

(defn text
  "Read at most 8 Mi UTF-16 chars without closing caller-owned streams."
  [input]
  (let [^Reader reader
        (cond
          (string? input) (StringReader. input)
          (instance? Reader input) input
          (or (bytes? input) (instance? InputStream input))
          (InputStreamReader.
           (if (bytes? input) (java.io.ByteArrayInputStream. input) input)
           (doto (.newDecoder StandardCharsets/UTF_8)
             (.onMalformedInput CodingErrorAction/REPORT)
             (.onUnmappableCharacter CodingErrorAction/REPORT)))
          :else (throw (ex-info "Expected text, UTF-8 bytes, Reader or InputStream" {})))
        buffer (char-array 4096)
        out (StringBuilder.)]
    (loop []
      (let [n (.read reader buffer)]
        (if (neg? n)
          (str out)
          (do
            (when (> (+ (.length out) n) max-input-chars)
              (throw (ex-info "Input exceeds the 8 Mi character limit" {})))
            (.append out buffer 0 n)
            (recur)))))))

(defn write-text! [output ^String value]
  (cond
    (instance? Writer output) (do (.write ^Writer output value) (.flush ^Writer output))
    (instance? OutputStream output) (do (.write ^OutputStream output (.getBytes value StandardCharsets/UTF_8))
                                        (.flush ^OutputStream output))
    :else (throw (ex-info "Expected Writer or OutputStream" {})))
  nil)

(defn key-string [key]
  (cond
    (string? key) key
    (keyword? key) (subs (str key) 1)
    :else (throw (ex-info "Codec object keys must be strings or keywords" {:key key}))))

(defn from-java [value]
  (cond
    (instance? Map value) (into {} (map (fn [[k v]]
                                          (when-not (string? k)
                                            (throw (ex-info "Decoded object keys must be strings" {:key k})))
                                          [k (from-java v)])) value)
    (instance? java.util.List value) (mapv from-java value)
    (instance? java.util.Set value) (set (map from-java value))
    :else value))

(defn to-java [value]
  (cond
    (map? value) (let [out (LinkedHashMap.)]
                   (doseq [k (data/sorted-keys value)]
                     (let [key (key-string k)]
                       (when (.containsKey out key)
                         (throw (ex-info "Object keys have the same encoded name" {:key key})))
                       (.put out key (to-java (get value k)))))
                   out)
    (vector? value) (ArrayList. ^java.util.Collection (mapv to-java value))
    (instance? clojure.lang.BigInt value) (biginteger value)
    (or (nil? value) (string? value) (boolean? value)
        (integer? value) (float? value) (decimal? value)
        (instance? java.time.temporal.TemporalAccessor value) (instance? java.util.Date value)) value
    :else (throw (ex-info "Unsupported codec value" {:type (str (class value))}))))

(defn valid? [parse input]
  (try (parse input) true (catch Exception _ false)))

(defn document-decoder [documents]
  (let [remaining (atom (seq documents))]
    (fn []
      (if-let [items @remaining]
        (let [value (first items)] (swap! remaining next) value)
        eof))))
