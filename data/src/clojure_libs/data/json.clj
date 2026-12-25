(ns clojure-libs.data.json
  (:refer-clojure :exclude [format])
  (:require [clojure-libs.data.internal :as internal])
  (:import [com.fasterxml.jackson.core JsonFactory JsonGenerator JsonParser JsonToken StreamReadConstraints]
           [com.fasterxml.jackson.core.util DefaultIndenter DefaultPrettyPrinter Separators Separators$Spacing]
           [java.io StringWriter]))

(def eof internal/eof)

(def ^:private factory
  (doto (JsonFactory.)
    (.setStreamReadConstraints
     (-> (StreamReadConstraints/builder)
         (.maxNestingDepth 100) (.maxStringLength internal/max-input-chars) (.build)))))

(deftype ^:private NumberToken [text])

(declare read-node)

(defn- read-node [^JsonParser parser raw?]
  (case (.name (.currentToken parser))
    "START_OBJECT"
    (loop [out {}]
      (if (= JsonToken/END_OBJECT (.nextToken parser))
        out
        (let [key (.currentName parser)]
          (.nextToken parser)
          (recur (assoc out key (read-node parser raw?))))))
    "START_ARRAY"
    (loop [out []]
      (if (= JsonToken/END_ARRAY (.nextToken parser))
        out
        (recur (conj out (read-node parser raw?)))))
    "VALUE_STRING" (.getText parser)
    "VALUE_TRUE" true
    "VALUE_FALSE" false
    "VALUE_NULL" nil
    "VALUE_NUMBER_INT" (if raw? (NumberToken. (.getText parser)) (.getNumberValue parser))
    "VALUE_NUMBER_FLOAT" (if raw? (NumberToken. (.getText parser)) (.getDecimalValue parser))
    (throw (ex-info "Unexpected JSON token" {}))))

(defn- parse-one [input raw?]
  (with-open [parser (.createParser factory ^String (internal/text input))]
    (when-not (.nextToken parser)
      (throw (ex-info "JSON input contains no value" {})))
    (let [value (read-node parser raw?)]
      (when (.nextToken parser)
        (throw (ex-info "JSON input contains multiple values" {})))
      value)))

(defn unmarshal "Decode exactly one JSON value with exact decimal numbers." [input]
  (parse-one input false))

(defn valid? [input] (internal/valid? unmarshal input))

(defn- pretty-printer []
  (-> (DefaultPrettyPrinter.
       (-> (Separators/createDefaultInstance)
           (.withObjectFieldValueSpacing Separators$Spacing/AFTER)
           (.withObjectEmptySeparator "") (.withArrayEmptySeparator "")))
      (.withObjectIndenter (DefaultIndenter. "  " "\n"))
      (.withArrayIndenter (DefaultIndenter. "  " "\n"))))

(defn- write-node [^JsonGenerator generator value]
  (cond
    (instance? NumberToken value) (.writeNumber generator ^String (.-text ^NumberToken value))
    (map? value)
    (let [entries (into (sorted-map) (map (fn [[k v]] [(internal/key-string k) v])) value)]
      (when-not (= (count entries) (count value))
        (throw (ex-info "Object keys have the same encoded name" {})))
      (.writeStartObject generator)
      (doseq [[key child] entries]
        (.writeFieldName generator ^String key)
        (write-node generator child))
      (.writeEndObject generator))
    (vector? value) (do (.writeStartArray generator)
                        (doseq [child value] (write-node generator child))
                        (.writeEndArray generator))
    (nil? value) (.writeNull generator)
    (string? value) (.writeString generator ^String value)
    (boolean? value) (.writeBoolean generator ^Boolean value)
    (or (integer? value) (decimal? value)) (.writeNumber generator (str value))
    (float? value) (if (Double/isFinite (double value))
                     (.writeNumber generator (str value))
                     (throw (ex-info "JSON does not support non-finite numbers" {})))
    :else (throw (ex-info "Unsupported JSON value" {:type (str (class value))}))))

(defn- encode [value pretty?]
  (let [out (StringWriter.)]
    (with-open [generator (.createGenerator factory out)]
      (when pretty? (.setPrettyPrinter generator (pretty-printer)))
      (write-node generator value))
    (str out (when pretty? "\n"))))

(defn marshal "Encode compact JSON with sorted object keys and no HTML escaping." [value]
  (encode value false))

(defn format "Sort keys, preserve number tokens and indent with two spaces." [input]
  (encode (parse-one input true) true))

(defn compact "Remove insignificant whitespace, preserving key order and number tokens." [input]
  (let [text (internal/text input)
        out (StringBuilder.)]
    (parse-one text true)
    ;; Validation comes first so removing whitespace also preserves string escape spelling.
    (loop [index 0 quoted? false escaped? false]
      (when (< index (count text))
        (let [ch (.charAt ^String text index)]
          (when (or quoted? (not (#{\space \newline \return \tab} ch)))
            (.append out ch))
          (recur (inc index)
                 (if (and (= ch \") (not escaped?)) (not quoted?) quoted?)
                 (and quoted? (= ch \\) (not escaped?))))))
    (str out)))

(defn new-decoder "Return a zero-arg decoder. EOF is clojure-libs.data.internal/eof." [input]
  (let [parser (.createParser factory ^String (internal/text input))]
    (fn []
      (if (.nextToken parser)
        (read-node parser false)
        (do (.close parser) eof)))))

(defn new-encoder "Return a function that writes one newline-terminated JSON value." [output]
  (fn [value] (internal/write-text! output (str (marshal value) "\n"))))
