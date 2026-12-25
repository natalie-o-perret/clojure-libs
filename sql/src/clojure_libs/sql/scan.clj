(ns clojure-libs.sql.scan
  "Explicit JDBC column bindings. Unknown columns and missing bindings are ignored."
  (:import [java.sql ResultSet]))

(defn column
  "Bind an exact SQL column label to a map key, optionally converting its JDBC value."
  ([label key] (column label key identity))
  ([label key decode]
   {:label label :key key :decode decode}))

(defn mapper
  "Build reusable bindings. The last binding for a label wins."
  [& columns]
  (into {} (map (juxt :label identity)) columns))

(defn row-reader
  "Compile bindings against a result set. Return a zero-argument reader of its current row."
  [bindings ^ResultSet rows]
  (let [metadata (.getMetaData rows)
        columns (into [] (keep (fn [index]
                                 (when-let [binding (get bindings (.getColumnLabel metadata index))]
                                   (assoc binding :index index))))
                      (range 1 (inc (.getColumnCount metadata))))]
    (fn []
      (reduce (fn [row {:keys [index key decode]}]
                (assoc row key (decode (.getObject rows (int index)))))
              {} columns))))
