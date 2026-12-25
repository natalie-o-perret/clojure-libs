(ns clojure-libs.data)

(defn sorted-keys
  "Map keys in deterministic lexical order. String keys match decoded codecs."
  [value]
  (sort-by (juxt str #(str (class %)) pr-str) (keys value)))

(defn walk
  "Visit (path, value) in pre-order, descending into maps and vectors only.
  The root path is []. Callback exceptions propagate unchanged."
  [value visit]
  (letfn [(step [path value]
            (visit path value)
            (cond
              (map? value) (doseq [key (sorted-keys value)]
                             (step (conj path key) (get value key)))
              (vector? value) (doseq [index (range (count value))]
                                (step (conj path index) (nth value index)))))]
    (step [] value)))

(defn transform
  "Return a non-mutating post-order transformation of maps and vectors.
  Calls f with (path, transformed-value), visiting map keys lexically."
  [value f]
  (letfn [(step [path value]
            (f path
               (cond
                 (map? value) (reduce (fn [out key]
                                        (assoc out key (step (conj path key) (get value key))))
                                      (empty value) (sorted-keys value))
                 (vector? value) (mapv #(step (conj path %1) %2) (range) value)
                 :else value)))]
    (step [] value)))
