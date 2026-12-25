(ns clojure-libs.data.pretty
  (:require [clojure.string :as str]
            [clojure-libs.data :as data]
            [clojure-libs.data.internal :as internal]
            [clojure-libs.data.json :as json]))

(defn- escape-control [match]
  (format "\\u%04x" (int (first match))))

(defn- terminal-text [value]
  (str/replace value #"[\u0000-\u001f\u007f-\u009f]" escape-control))

(defn title "Split snake, spinal, camel and acronym names into headings." [value]
  (let [chars (vec (str value))
        n (count chars)
        words (loop [i 0 start nil uppercase-run 0 out []]
                (if (= i n)
                  (cond-> out start (conj (apply str (subvec chars start n))))
                  (let [ch (nth chars i)
                        upper? (Character/isUpperCase ^char ch)]
                    (cond
                      (Character/isISOControl ^char ch)
                      (recur (inc i) nil 0
                             (conj (cond-> out start (conj (apply str (subvec chars start i))))
                                   (terminal-text (str ch))))
                      (not (Character/isLetterOrDigit ^char ch))
                      (recur (inc i) nil 0
                             (cond-> out start (conj (apply str (subvec chars start i)))))
                      (nil? start) (recur (inc i) i (if upper? 1 0) out)
                      (and upper?
                           (let [previous (nth chars (dec i))]
                             (or (Character/isLowerCase ^char previous)
                                 (Character/isDigit ^char previous)
                                 (and (> uppercase-run 1) (< (inc i) n)
                                      (Character/isLowerCase ^char (nth chars (inc i)))))))
                      (recur (inc i) i 1 (conj out (apply str (subvec chars start i))))
                      :else (recur (inc i) start (if upper? (inc uppercase-run) 0) out)))))]
    (str/join " " (map #(str (str/upper-case (subs % 0 1)) (subs % 1)) words))))

(defn- records? [value] (and (vector? value) (every? map? value)))
(defn- scalar? [value] (not (or (map? value) (vector? value))))
(defn- flat-rows? [rows]
  (every? (fn [row] (every? #(or (scalar? %) (and (vector? %) (every? scalar? %))) (vals row))) rows))

(defn- byte-columns [rows]
  (set (for [key (set (mapcat keys rows))
             :let [name (-> (internal/key-string key) str/lower-case (str/replace "-" "_"))
                   values (keep #(get % key) rows)]
             :when (or (= name "bytes") (str/ends-with? name "_bytes")
                       (and (or (= name "memory") (str/ends-with? name "_memory"))
                            (seq values)
                            (every? #(and (number? %) (>= (abs %) 1048576) (zero? (mod (abs %) 1024))) values)))]
         key)))

(defn- human-bytes [number]
  (loop [value (double number) units ["B" "KiB" "MiB" "GiB" "TiB" "PiB"]]
    (if (and (>= (abs value) 1024) (next units))
      (recur (/ value 1024) (next units))
      (str (if (== value (Math/rint value)) (str (bigint value)) (str value)) " " (first units)))))

(defn- cell [key value bytes]
  (-> (cond
        (and (contains? bytes key) (number? value)) (human-bytes value)
        (nil? value) ""
        (and (vector? value) (every? scalar? value)) (str/join ", " (map str value))
        (or (map? value) (vector? value)) (json/marshal value)
        :else (str value))
      terminal-text))

(defn- wrap-cell [text]
  (if (empty? text)
    [""]
    (loop [words (str/split text #" +") line "" out []]
      (if-let [word (first words)]
        (let [joined (str line (when (seq line) " ") word)]
          (cond
            (<= (count joined) 48) (recur (next words) joined out)
            (seq line) (recur words "" (conj out line))
            :else (let [parts (mapv #(apply str %) (partition-all 48 word))]
                    (recur (next words) (peek parts) (into out (pop parts))))))
        (conj out line)))))

(defn- metadata-line [metadata bytes]
  (str/join "  " (for [key (data/sorted-keys metadata)]
                   (str (title (internal/key-string key)) "=" (cell key (get metadata key) bytes)))))

(defn table
  "Render record maps as a deterministic rounded table, retaining row order."
  ([rows] (table "" rows))
  ([heading rows]
   (when-not (and (vector? rows) (every? map? rows))
     (throw (ex-info "Tables require a vector of maps" {})))
   (if (empty? rows)
     (str (when (seq heading) (str (title heading) "\n")) "(empty)\n")
     (let [keys (set (mapcat keys rows))
           constants (if (> (count rows) 1)
                       (into {} (for [key keys
                                      :let [value (get (first rows) key)]
                                      :when (and (some? value) (scalar? value)
                                                 (every? #(and (contains? % key) (= value (get % key))) (rest rows)))]
                                  [key value])) {})
           columns (sort-by (fn [key] [(if (some #(not (scalar? (get % key))) rows) 1 0)
                                       (internal/key-string key)])
                            (remove #(contains? constants %) keys))
           bytes (byte-columns rows)]
       (if (empty? columns)
         (str (metadata-line constants bytes) "\n")
         (let [headers (mapv #(title (internal/key-string %)) columns)
               cells (mapv (fn [row] (mapv #(wrap-cell (cell % (get row %) bytes)) columns)) rows)
               widths (mapv (fn [i] (apply max (count (nth headers i))
                                           (mapcat #(map count (nth % i)) cells))) (range (count columns)))
               title-space (if (seq heading)
                             (max 0 (- (+ 2 (count (title heading)))
                                       (+ (reduce + widths) (* 3 (count columns)) -1))) 0)
               widths (update widths (dec (count widths)) + title-space)
               right? (mapv (fn [key] (let [values (keep #(get % key) rows)]
                                        (and (seq values) (every? number? values)))) columns)
               border (fn [left middle right]
                        (str left (str/join middle (map #(apply str (repeat (+ % 2) "─")) widths)) right "\n"))
               line (fn [values numeric?]
                      (str "│ " (str/join " │ "
                                          (map-indexed
                                           (fn [i text]
                                             (let [padding (apply str (repeat (- (nth widths i) (count text)) " "))]
                                               (if (and numeric? (nth right? i)) (str padding text) (str text padding)))) values)) " │\n"))
               width (+ (reduce + widths) (* 3 (count columns)) -1)
               top (if (seq heading)
                     (str "╭" (apply str (repeat width "─")) "╮\n"
                          "│ " (title heading)
                          (apply str (repeat (max 0 (- width 1 (count (title heading)))) " ")) "│\n"
                          (border "├" "┬" "┤"))
                     (border "╭" "┬" "╮"))
               body (str/join (border "├" "┼" "┤")
                              (for [row cells
                                    :let [height (apply max (map count row))]]
                                (apply str (for [i (range height)]
                                             (line (mapv #(get % i "") row) true)))))
               rendered (str top (line headers false) (border "├" "┼" "┤") body
                             (border "╰" "┴" "╯"))]
           (if (seq constants)
             (str (apply str (for [key (data/sorted-keys constants)]
                               (str "├── " (title (internal/key-string key)) ": " (cell key (get constants key) bytes) "\n")))
                  "│\n├" (subs rendered 1))
             rendered)))))))

(defn- leaf? [value] (not (or (map? value) (records? value))))
(declare tree-node tree-object)

(defn- tree-object [object prefix]
  (let [keys (sort-by #(vector (if (leaf? (get object %)) 0 1) (internal/key-string %)) (keys object))]
    (apply str (map-indexed #(tree-node (internal/key-string %2) (get object %2) prefix (= %1 (dec (count keys)))) keys))))

(defn- tree-node [name value prefix last?]
  (let [connector (if last? "└── " "├── ")
        child-prefix (str prefix (if last? "    " "│   "))
        label (str prefix connector (title name))]
    (cond
      (map? value) (if (empty? value) (str label ": {}\n")
                       (str label "\n" (tree-object value child-prefix)))
      (records? value)
      (cond
        (empty? value) (str label ": []\n")
        (not (flat-rows? value))
        (str label "\n" (apply str (map-indexed #(tree-node (str "Item " (inc %1)) %2 child-prefix
                                                            (= %1 (dec (count value)))) value)))
        :else (let [lines (str/split-lines (table name value))
                    lines (update (vec lines) 0 #(str/replace-first % #"^╭" "├"))
                    lines (if last? lines (update lines (dec (count lines)) #(str/replace-first % #"^╰" "├")))]
                (apply str (map #(str prefix % "\n") lines))))
      :else (let [lines (wrap-cell (cell name value (byte-columns [{name value}])))]
              (str label ": " (first lines) "\n"
                   (apply str (map #(str child-prefix "    " % "\n") (rest lines))))))))

(defn tree "Render maps or vectors of records as a deterministic tree." [value]
  (cond
    (map? value) (tree-object value "")
    (records? value) (str "Items\n" (apply str (map-indexed #(tree-node (str "Item " (inc %1)) %2 ""
                                                                        (= %1 (dec (count value)))) value)))
    :else (throw (ex-info "Trees require a map or vector of maps" {}))))

(defn- requires-tree? [value]
  (cond
    (map? value) (some (fn [v]
                         (or (map? v)
                             (and (vector? v)
                                  (if (records? v) (not (flat-rows? v)) (some #(not (scalar? %)) v))))) (vals value))
    (records? value) (not (flat-rows? value))
    :else false))

(defn render
  "Return a tree, table or JSON fallback. With output, write only after rendering succeeds."
  ([value]
   (let [value (if (and (vector? value) (= 1 (count value)) (map? (first value))) (first value) value)]
     (cond
       (requires-tree? value) (tree value)
       (map? value)
       (let [sections (filter #(records? (get value %)) (data/sorted-keys value))
             metadata (apply dissoc value sections)]
         (if (seq sections)
           (str (when (seq metadata) (str (metadata-line metadata (byte-columns [metadata])) "\n\n"))
                (str/join "\n" (map #(table (internal/key-string %) (get value %)) sections)))
           (table [value])))
       (records? value) (table value)
       :else (str/replace (json/format (json/marshal value)) #"[\u007f-\u009f]" escape-control))))
  ([output value] (internal/write-text! output (render value))))
