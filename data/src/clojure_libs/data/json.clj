(ns clojure-libs.data.json
  (:refer-clojure :exclude [format])
  (:require [clojure-libs.data.internal :as internal])
  (:import [com.fasterxml.jackson.core JsonFactory JsonGenerator JsonParser JsonParser$Feature JsonToken StreamReadConstraints]
           [com.fasterxml.jackson.core.util DefaultIndenter DefaultPrettyPrinter Separators Separators$Spacing]
           [java.io IOException InputStream Reader StringReader StringWriter]
           [java.nio ByteBuffer CharBuffer]
           [java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets]))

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

(defn- utf8-reader [^InputStream input]
  (let [decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
        bytes (doto (ByteBuffer/allocate 4096) (.limit 0))
        chars (doto (CharBuffer/allocate 4096) (.limit 0))
        ended? (volatile! false)
        error (volatile! nil)]
    (proxy [Reader] []
      (read [buffer offset length]
        (when-not (.hasRemaining chars)
          (when @error (throw @error))
          (.clear chars)
          (loop []
            (let [result (.decode decoder bytes chars @ended?)]
              ;; Return the valid prefix before surfacing a later malformed UTF-8 sequence.
              (when (.isError result)
                (try (.throwException result)
                     (catch CharacterCodingException failure (vreset! error failure))))
              (if (or (pos? (.position chars)) @error @ended?)
                (.flip chars)
                (do
                  (.compact bytes)
                  (let [n (.read input (.array bytes) (.position bytes) (.remaining bytes))]
                    (cond
                      (neg? n) (vreset! ended? true)
                      (zero? n) (throw (IOException. "InputStream returned zero bytes"))
                      :else (.position bytes (+ (.position bytes) n))))
                  (.flip bytes)
                  (recur))))))
        (let [n (int (min length (.remaining chars)))]
          (cond
            (pos? n) (do (.get chars buffer offset n) n)
            @error (throw @error)
            :else -1)))
      (close [] nil))))

(defn- decoder-reader [input consumed ceiling]
  (let [^Reader source
        (cond
          (or (string? input) (bytes? input)) (StringReader. (internal/text input))
          (instance? Reader input) input
          (instance? InputStream input) (utf8-reader input)
          :else (throw (ex-info "Expected text, UTF-8 bytes, Reader or InputStream" {})))]
    (proxy [Reader] []
      (read [buffer offset length]
        (let [remaining (- @ceiling @consumed)]
          (when-not (pos? remaining)
            (throw (ex-info "JSON value exceeds the character limit" {})))
          (let [n (.read source buffer offset (int (min length remaining 4096)))]
            (when (pos? n) (vswap! consumed + n))
            n)))
      (close [] nil))))

(defn new-decoder
  "Return a lazy, incremental zero-arg decoder. EOF is clojure-libs.data.internal/eof.
   Each decode consumes at most 8 Mi UTF-16 chars, including separators. Caller streams stay open."
  [input]
  (let [limit internal/max-input-chars
        consumed (volatile! 0)
        ceiling (volatile! (+ limit 4096))
        state (volatile! nil)
        parser (delay (doto (.createParser factory ^Reader (decoder-reader input consumed ceiling))
                        (.disable JsonParser$Feature/AUTO_CLOSE_SOURCE)))]
    (fn []
      (cond
        (= eof @state) eof
        (instance? Exception @state) (throw @state)
        :else
        (try
          (let [^JsonParser parser @parser
                start (.getCharOffset (.currentLocation parser))]
            ;; Jackson may buffer ahead, but the allowance resets at each consumed value.
            (vreset! ceiling (+ start limit 4096))
            (let [value (if (.nextToken parser) (read-node parser false) eof)]
              (when (> (- (.getCharOffset (.currentLocation parser)) start) limit)
                (throw (ex-info "JSON value exceeds the character limit" {})))
              (when (= eof value)
                (.close parser)
                (vreset! state eof))
              value))
          (catch Exception error
            (vreset! state error)
            (when (realized? parser) (.close ^JsonParser @parser))
            (throw error)))))))

(defn new-encoder "Return a function that writes one newline-terminated JSON value." [output]
  (fn [value] (internal/write-text! output (str (marshal value) "\n"))))
