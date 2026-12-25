(ns clojure-libs.data.yaml
  (:refer-clojure :exclude [format])
  (:require [clojure.string :as str]
            [clojure-libs.data.internal :as internal])
  (:import [java.io StringWriter]
           [java.math BigInteger]
           [java.nio ByteBuffer]
           [java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets]
           [java.sql Timestamp]
           [java.time DateTimeException Instant LocalDate LocalDateTime LocalTime OffsetDateTime ZoneOffset]
           [java.time.format DateTimeFormatter DateTimeFormatterBuilder ResolverStyle]
           [java.time.temporal ChronoField]
           [java.util Base64 BitSet Date]
           [org.yaml.snakeyaml DumperOptions DumperOptions$FlowStyle DumperOptions$LineBreak DumperOptions$ScalarStyle LoaderOptions Yaml]
           [org.yaml.snakeyaml.comments CommentType]
           [org.yaml.snakeyaml.composer Composer]
           [org.yaml.snakeyaml.constructor Construct SafeConstructor]
           [org.yaml.snakeyaml.emitter Emitter]
           [org.yaml.snakeyaml.events CollectionEndEvent CollectionStartEvent CommentEvent DocumentEndEvent DocumentStartEvent ImplicitTuple MappingStartEvent ScalarEvent SequenceStartEvent StreamEndEvent]
           [org.yaml.snakeyaml.nodes MappingNode NodeId NodeTuple ScalarNode SequenceNode Tag]
           [org.yaml.snakeyaml.parser Parser ParserImpl]
           [org.yaml.snakeyaml.reader StreamReader]
           [org.yaml.snakeyaml.representer Representer]
           [org.yaml.snakeyaml.resolver Resolver]
           [org.yaml.snakeyaml.scanner Scanner ScannerImpl]
           [org.yaml.snakeyaml.tokens CommentToken DirectiveToken StreamStartToken Token$ID]))

(def eof internal/eof)

(def ^:private decimal-pattern #"[-+]?(?:\.[0-9]+|[0-9]+(?:\.[0-9]*)?)(?:[eE][-+]?[0-9]+)?")
(def ^:private min-signed (BigInteger/valueOf Long/MIN_VALUE))
(def ^:private max-signed (BigInteger/valueOf Long/MAX_VALUE))
(def ^:private max-unsigned (BigInteger. "18446744073709551615"))
(def ^:private scalar-literals
  (merge (zipmap ["true" "True" "TRUE"] (repeat [Tag/BOOL true]))
         (zipmap ["false" "False" "FALSE"] (repeat [Tag/BOOL false]))
         (zipmap ["" "~" "null" "Null" "NULL"] (repeat [Tag/NULL nil]))
         (zipmap [".nan" ".NaN" ".NAN"] (repeat [Tag/FLOAT Double/NaN]))
         (zipmap [".inf" ".Inf" ".INF" "+.inf" "+.Inf" "+.INF"] (repeat [Tag/FLOAT Double/POSITIVE_INFINITY]))
         (zipmap ["-.inf" "-.Inf" "-.INF"] (repeat [Tag/FLOAT Double/NEGATIVE_INFINITY]))
         {"<<" [Tag/MERGE "<<"]}))
(def ^:private date-format
  (.withResolverStyle (DateTimeFormatter/ofPattern "uuuu-M-d") ResolverStyle/STRICT))

(defn- time-format []
  (let [builder (doto (DateTimeFormatterBuilder.)
                  (.appendPattern "H:m:s") (.appendFraction ChronoField/NANO_OF_SECOND 0 9 true))]
    (.withResolverStyle (.toFormatter builder) ResolverStyle/STRICT)))

(def ^:private local-time-format (time-format))

(defn- timestamp [value]
  (when (re-find #"^[0-9]{4}-" value)
    (try
      (if-let [[_ date separator clock zone sign hours minutes]
               (re-matches #"([0-9]{4}-[0-9]{1,2}-[0-9]{1,2})([Tt]| +)([0-9]{1,2}:[0-9]{1,2}:[0-9]{1,2}(?:[.,][0-9]+)?)(Z|([+-])([0-9]{2}):([0-9]{2}))?" value)]
        (when (if (= " " (subs separator 0 1)) (nil? zone) (some? zone))
          (let [hours (if hours (Long/parseLong hours) 0)
                minutes (if minutes (Long/parseLong minutes) 0)
                clock (-> clock (str/replace "," ".") (str/replace #"(\.[0-9]{9})[0-9]+" "$1"))]
            (when (and (<= hours 24) (<= minutes 60))
              (-> (LocalDateTime/of (LocalDate/parse date date-format) (LocalTime/parse clock local-time-format))
                  (.toInstant ZoneOffset/UTC)
                  (.minusSeconds (* (if (= sign "-") -1 1) (+ (* hours 3600) (* minutes 60))))))))
        (when (re-matches #"[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}" value)
          (.toInstant (.atStartOfDay (LocalDate/parse value date-format) ZoneOffset/UTC))))
      (catch DateTimeException _ nil))))

(defn- bounded-integer [value radix]
  (let [[_ sign digits] (re-matches #"([+-]?)(.*)" value)
        pattern (case radix 2 #"[01]+" 8 #"[0-7]+" 10 #"[0-9]+" 16 #"[0-9a-fA-F]+")
        significant (str/replace digits #"^0+" "")]
    (when (and (re-matches pattern digits)
               (<= (count significant) (case radix 2 64 8 22 10 20 16 16)))
      (let [number (BigInteger. (str (when (= sign "-") "-") (if (empty? significant) "0" significant)) radix)]
        (cond
          (and (<= (.compareTo number max-signed) 0) (>= (.compareTo number min-signed) 0)) (.longValue number)
          (and (empty? sign) (not (neg? (.signum number))) (<= (.compareTo number max-unsigned) 0)) number)))))

(defn- auto-integer [value]
  (let [[_ sign digits] (re-matches #"([+-]?)(.*)" value)
        prefix (when (>= (count digits) 2) (str/lower-case (subs digits 0 2)))
        radix (case prefix "0b" 2 "0o" 8 "0x" 16 (if (and (> (count digits) 1) (str/starts-with? digits "0")) 8 10))
        digits (if (#{"0b" "0o" "0x"} prefix) (subs digits 2) digits)]
    (when-not (#{\+ \-} (first digits))
      (bounded-integer (str sign digits) radix))))

(defn- finite-float [value]
  (when (re-matches decimal-pattern value)
    (try
      (let [number (Double/parseDouble value)]
        (when (Double/isFinite number) number))
      (catch NumberFormatException _ nil))))

(defn- scalar-value [value timestamps?]
  (if-let [literal (find scalar-literals value)]
    (val literal)
    (if-let [instant (when timestamps? (timestamp value))]
      [Tag/TIMESTAMP instant]
      (let [hint (first value)
            plain (str/replace value "_" "")
            integer (when (and hint (str/includes? "+-0123456789" (str hint)))
                      (or (auto-integer plain)
                          (cond
                            (str/starts-with? plain "0b") (bounded-integer (subs plain 2) 2)
                            (str/starts-with? plain "-0b") (bounded-integer (str "-" (subs plain 3)) 2)
                            (str/starts-with? plain "0o") (bounded-integer (subs plain 2) 8)
                            (str/starts-with? plain "-0o") (bounded-integer (str "-" (subs plain 3)) 8))))
            number (when (and (nil? integer) hint (str/includes? "+-0123456789." (str hint))
                              (or (not= hint \.) (not (re-find #"[^0-9]_|_[^0-9]|_$" value))))
                     (finite-float plain))]
        (cond
          (some? integer) [Tag/INT integer]
          (some? number) [Tag/FLOAT number]
          :else [Tag/STR value])))))

(defn- resolver []
  (proxy [Resolver] []
    (resolve [kind value implicit?]
      (if (and (= kind NodeId/scalar) implicit?)
        (first (scalar-value value true))
        (proxy-super resolve kind value implicit?)))))

(def ^:private allowed-tags
  #{Tag/STR Tag/BOOL Tag/INT Tag/FLOAT Tag/NULL Tag/TIMESTAMP Tag/BINARY
    Tag/MAP Tag/SEQ Tag/SET Tag/OMAP Tag/PAIRS Tag/MERGE Tag/YAML})

(defn- binary-value [value]
  (let [value (str/replace value #"[\r\n]" "")]
    (when-not (zero? (mod (count value) 4))
      (throw (ex-info "YAML binary data requires standard base64 padding" {})))
    (let [bytes (.decode (Base64/getDecoder) ^String value)]
      (try
        (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                        (.onMalformedInput CodingErrorAction/REPORT)
                        (.onUnmappableCharacter CodingErrorAction/REPORT))
                      (ByteBuffer/wrap bytes)))
        (catch CharacterCodingException _ bytes)))))

(defn- timestamp-value [^Instant instant text]
  (let [[zone _ sign hours minutes] (or (re-find #"(Z|([+-])([0-9]{2}):([0-9]{2}))$" text) ["Z"])
        offset (if hours (* (if (= sign "-") -1 1) (+ (* (Long/parseLong hours) 3600) (* (Long/parseLong minutes) 60))) 0)
        value (proxy [Timestamp clojure.lang.IMeta] [(.toEpochMilli instant)]
                (meta [] {::offset-seconds offset ::zone zone}))]
    (.setNanos ^Timestamp value (.getNano instant))
    value))

(defn- scalar-object [^ScalarNode node]
  (let [tag (.getTag node)
        value (.getValue node)
        [resolved result] (when (#{Tag/BOOL Tag/INT Tag/FLOAT Tag/NULL Tag/TIMESTAMP} tag)
                            (scalar-value value (= tag Tag/TIMESTAMP)))]
    (cond
      (= tag Tag/STR) value
      (= tag Tag/BINARY) (binary-value value)
      (= tag Tag/TIMESTAMP) (if (= resolved Tag/TIMESTAMP) (timestamp-value result value)
                                (throw (ex-info "YAML scalar does not match its explicit timestamp tag" {})))
      (not (#{Tag/BOOL Tag/INT Tag/FLOAT Tag/NULL} tag)) value
      (= tag resolved) result
      (and (= tag Tag/FLOAT) (= resolved Tag/INT) (instance? Long result)) (double result)
      :else (throw (ex-info "YAML scalar does not match its explicit tag" {:value value :tag (str tag)})))))

(defn- constructor [loading]
  (proxy [SafeConstructor] [loading]
    (getConstructor [node]
      (let [tag (.getTag node)]
        (when-not (allowed-tags tag)
          (throw (ex-info "YAML custom tags are not allowed" {:tag (str tag)})))
        (if (instance? ScalarNode node)
          (reify Construct
            (construct [_ scalar] (scalar-object scalar))
            (construct2ndStep [_ _ _] (throw (ex-info "Recursive YAML scalars are not allowed" {}))))
          (try
            (.setTag node (if (= NodeId/mapping (.getNodeId node)) Tag/MAP Tag/SEQ))
            (proxy-super getConstructor node)
            (finally (.setTag node tag))))))))

(defn- dumping [comments?]
  (doto (DumperOptions.)
    (.setIndent 2) (.setIndicatorIndent 2) (.setIndentWithIndicator true)
    (.setSplitLines false) (.setProcessComments comments?)
    (.setDefaultFlowStyle DumperOptions$FlowStyle/BLOCK)
    (.setLineBreak DumperOptions$LineBreak/UNIX)))

(defn- loading-options [comments?]
  (doto (LoaderOptions.)
    (.setAllowDuplicateKeys false) (.setAllowRecursiveKeys false)
    (.setMaxAliasesForCollections 0) (.setNestingDepthLimit 50)
    (.setCodePointLimit internal/max-input-chars) (.setProcessComments comments?)))

(defn- codec []
  (let [loading (loading-options false)
        output (dumping false)]
    (Yaml. (constructor loading) (Representer. output) output loading (resolver))))

(def ^:private max-syntax-tokens 250000)

(defn- apply-edits [^String text edits]
  (if (empty? edits)
    text
    (let [output (StringBuilder.)]
      (loop [edits (seq edits) point 0 offset 0]
        (if-let [[start end replacement] (first edits)]
          (let [start-offset (.offsetByCodePoints text offset (- start point))
                end-offset (.offsetByCodePoints text start-offset (- end start))]
            (.append output text offset start-offset)
            (.append output ^String replacement)
            (recur (next edits) end end-offset))
          (do (.append output text offset (.length text)) (str output)))))))

(defn- source-metadata [text retain?]
  (let [options (doto (LoaderOptions.) (.setProcessComments true)
                      (.setCodePointLimit internal/max-input-chars))
        scanner (ScannerImpl. (StreamReader. ^String text) options)]
    (loop [comments [] count 0]
      (when (= count max-syntax-tokens)
        (throw (ex-info "YAML syntax token limit exceeded" {})))
      (.peekToken scanner)
      (let [token (.getToken scanner)]
        (when (= Token$ID/Alias (.getTokenId token))
          (throw (ex-info "YAML aliases are not allowed" {})))
        (when (and (instance? DirectiveToken token) (= "YAML" (.getName token))
                   (not= [1 1] (vec (.getValue token))))
          (throw (ex-info "YAML version directive must be 1.1" {})))
        (when (and (instance? DirectiveToken token) (not (#{"YAML" "TAG"} (.getName token))))
          (throw (ex-info "Unknown YAML directive" {})))
        (if (= Token$ID/StreamEnd (.getTokenId token))
          comments
          (recur (cond-> comments
                   (and retain? (instance? CommentToken token))
                   (conj (CommentEvent. (.getCommentType token) (.getValue token)
                                        (.getStartMark token) (.getEndMark token))))
                 (inc count)))))))

(defn- untyped-tag-event [event]
  (cond
    (and (instance? ScalarEvent event) (= "!" (.getTag event)))
    (ScalarEvent. (.getAnchor event) nil (ImplicitTuple. (.isPlain event) (not (.isPlain event))) (.getValue event)
                  (.getStartMark event) (.getEndMark event) (.getScalarStyle event))
    (and (instance? CollectionStartEvent event) (= "!" (.getTag event)))
    (if (instance? MappingStartEvent event)
      (MappingStartEvent. (.getAnchor event) nil true (.getStartMark event) (.getEndMark event) (.getFlowStyle event))
      (SequenceStartEvent. (.getAnchor event) nil true (.getStartMark event) (.getEndMark event) (.getFlowStyle event)))
    :else event))

(defn- next-document-parser [^Scanner scanner]
  (while (#{Token$ID/Comment Token$ID/DocumentEnd} (.getTokenId (.peekToken scanner)))
    (.getToken scanner))
  (let [token (.peekToken scanner)
        start (volatile! (StreamStartToken. (.getStartMark token) (.getStartMark token)))]
    (when-not (#{Token$ID/Directive Token$ID/DocumentStart Token$ID/StreamEnd} (.getTokenId token))
      (throw (ex-info "Expected a YAML document start" {})))
    ;; Fresh parser state keeps tag handles scoped to their document.
    (doto (ParserImpl.
           (proxy [Scanner] []
             (peekToken [] (or @start (.peekToken scanner)))
             (getToken [] (if-let [token @start]
                            (do (vreset! start nil) token)
                            (do (.peekToken scanner) (.getToken scanner))))
             (checkToken [choices]
               (let [id (.getTokenId (or @start (.peekToken scanner)))]
                 (if (instance? Token$ID choices)
                   (= id choices)
                   (or (empty? choices) (boolean (some #{id} choices))))))
             (resetDocumentIndex [] (.resetDocumentIndex scanner))))
      (.getEvent))))

(defn- parse-events [text options]
  (let [scanner (ScannerImpl. (StreamReader. ^String text) options)]
    (loop [parser (ParserImpl. scanner) events []]
      (let [event (untyped-tag-event (.getEvent ^Parser parser))
            events (conj events event)]
        (cond
          (instance? StreamEndEvent event) events
          (instance? DocumentEndEvent event) (recur (next-document-parser scanner) events)
          :else (recur parser events))))))

(defn documents
  "Decode the complete safe YAML stream. Aliases, duplicate keys and custom tags fail."
  [input]
  (let [text (internal/text input)
        _ (source-metadata text false)
        loading (loading-options false)
        remaining (volatile! (seq (parse-events text loading)))
        parser (reify Parser
                 (checkEvent [_ id] (boolean (some-> (first @remaining) (.is id))))
                 (peekEvent [_] (first @remaining))
                 (getEvent [_] (let [event (first @remaining)] (vswap! remaining next) event)))
        loading-constructor (doto (constructor loading) (.setAllowDuplicateKeys false))]
    (.setComposer loading-constructor (Composer. parser (resolver) loading))
    (loop [docs []]
      (if (.checkData loading-constructor)
        (recur (conj docs (internal/from-java (.getData loading-constructor))))
        (if (seq docs) docs (throw (ex-info "YAML input contains no documents" {})))))))

(defn unmarshal
  "Decode exactly one safe YAML document. Use documents for streams."
  [input]
  (let [docs (documents input)]
    (when-not (= 1 (count docs)) (throw (ex-info "Expected one YAML document" {})))
    (first docs)))

(defn- timestamp-text [^Instant instant]
  (or (when (timestamp (str instant)) (str instant))
      (some (fn [[seconds zone]]
              (let [local (LocalDateTime/ofInstant (.plusSeconds instant seconds) ZoneOffset/UTC)
                    text (str (.format local DateTimeFormatter/ISO_LOCAL_DATE_TIME) zone)]
                (when (timestamp text) text)))
            [[90000 "+24:60"] [-90000 "-24:60"]])
      (throw (ex-info "Timestamp cannot be represented as a Go YAML timestamp" {}))))

(defn- date-text [^Date value]
  (let [instant (.toInstant value)]
    (if-let [zone (::zone (meta value))]
      (str (.format (LocalDateTime/ofInstant (.plusSeconds instant (::offset-seconds (meta value))) ZoneOffset/UTC)
                    DateTimeFormatter/ISO_LOCAL_DATE_TIME) zone)
      (timestamp-text instant))))

(defn- represent-node [^Yaml yaml value depth]
  (when (> depth 50) (throw (ex-info "YAML nesting depth limit exceeded" {})))
  (cond
    (map? value)
    (let [entries (sort-by first (map (fn [[key child]] [(internal/key-string key) child]) value))]
      (when-not (= (count entries) (count (set (map first entries))))
        (throw (ex-info "Object keys have the same encoded name" {})))
      (MappingNode. Tag/MAP
                    (mapv (fn [[key child]] (NodeTuple. (.represent yaml key) (represent-node yaml child (inc depth)))) entries)
                    DumperOptions$FlowStyle/BLOCK))
    (vector? value) (SequenceNode. Tag/SEQ (mapv #(represent-node yaml % (inc depth)) value) DumperOptions$FlowStyle/BLOCK)
    (bytes? value) (ScalarNode. Tag/BINARY (.encodeToString (Base64/getEncoder) ^bytes value) nil nil DumperOptions$ScalarStyle/PLAIN)
    (or (instance? Date value) (instance? Instant value) (instance? OffsetDateTime value)
        (instance? LocalDate value) (instance? LocalDateTime value))
    (let [text (str (cond
                      (instance? java.sql.Date value) (.toLocalDate ^java.sql.Date value)
                      (instance? Date value) (date-text value)
                      (instance? Instant value) (timestamp-text value)
                      (instance? OffsetDateTime value) (timestamp-text (.toInstant ^OffsetDateTime value))
                      (instance? LocalDateTime value) (timestamp-text (.toInstant ^LocalDateTime value ZoneOffset/UTC))
                      :else value))]
      (when-not (timestamp text) (throw (ex-info "Timestamp cannot be represented as a Go YAML timestamp" {})))
      (ScalarNode. Tag/TIMESTAMP text nil nil DumperOptions$ScalarStyle/PLAIN))
    :else
    (let [value (internal/to-java value)]
      (when (instance? java.time.temporal.TemporalAccessor value)
        (throw (ex-info "Unsupported YAML temporal value" {:type (str (class value))})))
      (when (and (integer? value)
                 (or (neg? (.compareTo (biginteger value) min-signed)) (pos? (.compareTo (biginteger value) max-unsigned))))
        (throw (ex-info "YAML integer is outside the signed/unsigned 64-bit range" {})))
      (if (decimal? value)
        (let [number (double value)]
          (when-not (Double/isFinite number)
            (throw (ex-info "YAML decimal cannot be represented as a finite float64" {})))
          (.represent yaml number))
        (.represent yaml value)))))

(defn marshal "Encode deterministic two-space YAML." [value]
  (let [yaml (codec)
        node (represent-node yaml value 0)
        output (StringWriter.)
        _ (.serialize yaml node output)
        text (internal/text (str output))]
    (source-metadata text false)
    text))

(defn- event-index [event] (.getIndex (.getStartMark event)))

(defn- syntax-events [text]
  (let [comments (source-metadata text true)
        events (parse-events text (loading-options true))
        present (set (map event-index (filter #(instance? CommentEvent %) events)))
        missing (remove #(contains? present (event-index %)) comments)]
    ;; SnakeYAML's parser skips comments after explicit document-end markers.
    (loop [events (seq events) comments (seq missing) out []]
      (cond
        (nil? events) (into out comments)
        (and comments (< (event-index (first comments)) (event-index (first events))))
        (recur events (next comments) (conj out (first comments)))
        :else (recur (next events) comments (conj out (first events)))))))

(defn- formatting-events [events]
  (loop [events (seq events) out [] pending-end nil previous nil document 0 collections []]
    (if-let [event (first events)]
      (if (instance? DocumentEndEvent event)
        (recur (next events) out (DocumentEndEvent. (.getStartMark event) (.getEndMark event) false) event document collections)
        (let [comment? (instance? CommentEvent event)
              out (cond-> out (and pending-end (not comment?)) (conj pending-end))
              event (cond
                      (and comment? (or (instance? DocumentStartEvent previous)
                                        (instance? DocumentEndEvent previous))
                           (= CommentType/IN_LINE (.getCommentType event)))
                      (CommentEvent. CommentType/BLOCK (.getValue event) (.getStartMark event) (.getEndMark event))
                      (instance? DocumentStartEvent event)
                      (DocumentStartEvent. (.getStartMark event) (.getEndMark event) (pos? document) nil nil)
                      (and (instance? ScalarEvent event) (instance? DocumentStartEvent previous)
                           (= "" (.getValue event)) (nil? (.getTag event))
                           (= DumperOptions$ScalarStyle/PLAIN (.getScalarStyle event)))
                      (ScalarEvent. (.getAnchor event) nil (.getImplicit event) "null"
                                    (.getStartMark event) (.getEndMark event) (.getScalarStyle event))
                      (and (instance? ScalarEvent event)
                           (or (and (.isPlain event) (str/includes? (.getValue event) "\n"))
                               (and (or (.isPlain event) (.isSQuoted event)) (str/includes? (.getValue event) "\t"))))
                      (let [style (if (or (some true? collections)
                                          (and (str/includes? (.getValue event) "\t")
                                               (or (.isSQuoted event) (not (str/includes? (.getValue event) "\n")))))
                                    DumperOptions$ScalarStyle/DOUBLE_QUOTED DumperOptions$ScalarStyle/LITERAL)]
                        (ScalarEvent. (.getAnchor event) (.getTag event)
                                      (if (.getTag event) (.getImplicit event) (ImplicitTuple. false true))
                                      (.getValue event) (.getStartMark event) (.getEndMark event) style))
                      :else event)]
          (recur (next events) (conj out event) (when comment? pending-end)
                 (if comment? previous event)
                 (if (instance? DocumentStartEvent event) (inc document) document)
                 (cond
                   (instance? CollectionStartEvent event) (conj collections (= DumperOptions$FlowStyle/FLOW (.getFlowStyle event)))
                   (instance? CollectionEndEvent event) (pop collections)
                   :else collections))))
      (cond-> out pending-end (conj pending-end)))))

(defn- syntax-content [events]
  {:nodes (vec (keep (fn [event]
                       (cond
                         (instance? ScalarEvent event)
                         [(.getEventId event) (.getValue event) (.getTag event) (.getScalarStyle event) (.getAnchor event)]
                         (instance? CollectionStartEvent event)
                         [(.getEventId event) (.getFlowStyle event) (.getTag event) (.getAnchor event)]
                         (or (instance? CollectionEndEvent event) (instance? DocumentStartEvent event)) [(.getEventId event)])) events))
   :comments (vec (keep #(when (and (instance? CommentEvent %)
                                    (not= CommentType/BLANK_LINE (.getCommentType %)))
                           (.getValue %)) events))})

(defn- plain-scalar [^ScalarEvent event]
  (let [tag (.getTag event)
        prefix (str (when-let [anchor (.getAnchor event)] (str "&" anchor " "))
                    (when tag (str "!!" (subs tag (count Tag/PREFIX)) " ")))
        value (.getValue event)]
    (if (empty? value) (str/trimr prefix) (str prefix value))))

(defn- restore-plain-scalars [events text]
  (let [wanted (filter #(instance? ScalarEvent %) events)
        actual (filter #(instance? ScalarEvent %) (syntax-events text))]
    (when-not (= (count wanted) (count actual))
      (throw (ex-info "YAML emitter changed the scalar count" {})))
    (apply-edits text
                 (keep (fn [[^ScalarEvent original ^ScalarEvent emitted]]
                         (when (and (.isPlain original) (= (.getValue original) (.getValue emitted))
                                    (not (re-find #"[\r\n]" (.getValue original)))
                                    (or (not (.isPlain emitted)) (not= (.getTag original) (.getTag emitted))))
                           [(event-index emitted) (.getIndex (.getEndMark emitted)) (plain-scalar original)]))
                       (map vector wanted actual)))))

(defn- tab-marker [events]
  (let [pieces (vec (mapcat (fn [event]
                              (cond
                                (instance? ScalarEvent event) (keep identity [(.getValue event) (.getAnchor event)])
                                (instance? CommentEvent event) [(.getValue event)]
                                (instance? CollectionStartEvent event) (keep identity [(.getAnchor event)]))) events))
        counts (int-array 6400)]
    (doseq [^String piece pieces index (range (.length piece))
            :let [ch (int (.charAt piece index))] :when (<= 0xe000 ch 0xf8ff)]
      (aset-int counts (- ch 0xe000) (inc (aget counts (- ch 0xe000)))))
    (let [index (apply min-key #(aget counts %) (range 6400))
          first-char (char (+ 0xe000 index))]
      (if (zero? (aget counts index))
        (str first-char)
        (let [following (BitSet. 6400)]
          (.set following index)
          (doseq [^String piece pieces index (range (dec (.length piece)))
                  :when (= first-char (.charAt piece index))
                  :let [ch (int (.charAt piece (inc index)))] :when (<= 0xe000 ch 0xf8ff)]
            (.set following (- ch 0xe000)))
          (let [second-index (.nextClearBit following 0)]
            (when (>= second-index 6400) (throw (ex-info "YAML tab marker budget exceeded" {})))
            (str first-char (char (+ 0xe000 second-index)))))))))

(defn- block-tabs? [event]
  (and (instance? ScalarEvent event) (or (.isLiteral event) (.isFolded event))
       (str/includes? (.getValue event) "\t")))

(defn format
  "Format every document, retaining comments, scalar styles and mapping order."
  [input]
  (let [text (internal/text input)
        _ (documents text)
        events (formatting-events (syntax-events text))
        ;; SnakeYAML otherwise changes tab-containing block scalars into quoted scalars.
        marker (when (some block-tabs? events) (tab-marker events))
        output (StringWriter.)
        emitter (Emitter. output (dumping true))]
    (doseq [event events]
      (.emit emitter (if (block-tabs? event)
                       (ScalarEvent. (.getAnchor event) (.getTag event) (.getImplicit event)
                                     (str/replace (.getValue event) "\t" marker)
                                     (.getStartMark event) (.getEndMark event) (.getScalarStyle event))
                       event)))
    (let [emitted (cond-> (str output) marker (str/replace marker "\t"))
          result (str/replace (restore-plain-scalars events emitted) #"(?m)^--- " "---\n")]
      (when-not (= (syntax-content events) (syntax-content (syntax-events result)))
        (throw (ex-info "YAML syntax or comments cannot be preserved safely" {})))
      result)))

(defn valid? [input] (internal/valid? documents input))

(defn new-decoder "Return a buffered document decoder. The whole stream is validated first." [input]
  (internal/document-decoder (documents input)))

(defn new-encoder "Return a function that writes YAML documents separated by markers." [output]
  (let [written? (atom false)]
    (fn [value]
      (let [encoded (marshal value)]
        (internal/write-text! output (str (when @written? "---\n") encoded))
        (reset! written? true)
        nil))))
