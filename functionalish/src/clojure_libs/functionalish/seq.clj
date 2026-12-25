(ns clojure-libs.functionalish.seq
  "Sequence additions. Use clojure.core for ordinary collection operations."
  (:require [clojure-libs.functionalish.option :as option]))

(defn choose
  "Lazy map that keeps Some, including Some nil and Some false."
  [f items]
  (letfn [(step [remaining]
            (lazy-seq
             (loop [xs (seq remaining)]
               (when xs
                 (let [o (f (first xs))]
                   (if (option/some? o)
                     (cons (option/unwrap o) (step (rest xs)))
                     (recur (next xs))))))))]
    (step items)))

(defn try-pick [f items]
  (reduce (fn [_ item]
            (let [o (f item)]
              (if (option/some? o) (reduced o) o)))
          (option/none) items))

(defn try-head [items]
  (if-let [xs (seq items)] (option/some (first xs)) (option/none)))

(defn try-last [items]
  (reduce (fn [_ item] (option/some item)) (option/none) items))

(defn try-item [index items]
  (if (neg? index) (option/none) (try-head (drop index items))))

(defn try-find [pred items]
  (try-pick #(if (pred %) (option/some %) (option/none)) items))

(defn try-find-index [pred items]
  (try-pick (fn [[i value]] (if (pred value) (option/some i) (option/none)))
            (map-indexed vector items)))

(defn try-find-back [pred items]
  (reduce (fn [found item] (if (pred item) (option/some item) found))
          (option/none) items))

(defn try-find-index-back [pred items]
  (reduce (fn [found [i item]] (if (pred item) (option/some i) found))
          (option/none) (map-indexed vector items)))

(defn try-exactly-one [items]
  (if-let [xs (seq items)]
    (if (next xs) (option/none) (option/some (first xs)))
    (option/none)))

(defn try-reduce [f items]
  (if-let [xs (seq items)]
    (option/some (reduce f (first xs) (next xs)))
    (option/none)))

(defn fold-back [f initial items]
  (reduce (fn [acc item] (f item acc)) initial (rseq (vec items))))

(defn try-reduce-back [f items]
  (try-reduce (fn [acc item] (f item acc)) (rseq (vec items))))

(defn scan-back [f initial items]
  (reverse (reductions (fn [acc item] (f item acc)) initial (rseq (vec items)))))

(defn map-fold
  "f takes state and item, returning [mapped-value next-state]. Returns [values final-state]."
  [f initial items]
  (reduce (fn [[values state] item]
            (let [[value next-state] (f state item)]
              [(conj values value) next-state]))
          [[] initial] items))

(defn distinct-by [key-fn items]
  (letfn [(step [seen remaining]
            (lazy-seq
             (when-let [xs (seq remaining)]
               (let [value (first xs)
                     k (key-fn value)]
                 (if (contains? seen k)
                   (step seen (rest xs))
                   (cons value (step (conj seen k) (rest xs))))))))]
    (step #{} items)))

(defn insert-at
  "Lazy insertion. An index outside [0,length] leaves the input unchanged."
  [index value items]
  (letfn [(step [i remaining]
            (lazy-seq
             (if (= i index)
               (cons value remaining)
               (when-let [xs (seq remaining)]
                 (cons (first xs) (step (inc i) (rest xs)))))))]
    (if (neg? index) items (step 0 items))))

(defn remove-at [index items]
  (sequence (comp (map-indexed vector)
                  (remove #(= index (first %)))
                  (map second)) items))

(defn update-at [index value items]
  (map-indexed (fn [i old] (if (= i index) value old)) items))

(defn permute
  "Place input i at destination (index-fn i). Reject non-bijective permutations."
  [index-fn items]
  (let [items (vec items)
        n (count items)
        destinations (mapv index-fn (range n))]
    (when-not (and (every? #(and (integer? %) (<= 0 % (dec n))) destinations)
                   (= n (count (set destinations))))
      (throw (ex-info "seq: permutation must be a bijection of input indices"
                      {:destinations destinations :length n})))
    (reduce-kv (fn [out i destination] (assoc out destination (nth items i)))
               (vec (repeat n nil)) destinations)))

(defn split-into
  "Eagerly split into at most n balanced vectors, larger chunks first."
  [n items]
  (if (pos? n)
    (let [items (vec items)
          length (count items)]
      (if (zero? length) []
          (let [n (min n length)
                base (quot length n)
                extra (rem length n)]
            (loop [i 0 offset 0 out []]
              (if (= i n) out
                  (let [end (+ offset base (if (< i extra) 1 0))]
                    (recur (inc i) end (conj out (subvec items offset end)))))))))
    []))

(defn transpose
  "Eager ragged transpose. Missing cells are skipped, not padded."
  [rows]
  (let [rows (mapv vec rows)
        width (reduce max 0 (map count rows))]
    (mapv (fn [column]
            (reduce (fn [out row]
                      (if (< column (count row)) (conj out (nth row column)) out))
                    [] rows))
          (range width))))

(defn unfold
  "f returns None to stop, or Some [value next-state]."
  [f seed]
  (lazy-seq
   (let [o (f seed)]
     (when (option/some? o)
       (let [[value next-state] (option/unwrap o)]
         (cons value (unfold f next-state)))))))

(defn compare-with [cmp a b]
  (loop [a (seq a) b (seq b)]
    (cond (nil? a) (if (nil? b) 0 -1)
          (nil? b) 1
          :else (let [c (cmp (first a) (first b))]
                  (if (zero? c) (recur (next a) (next b)) c)))))

(defn- try-extreme-by [better? key-fn items]
  (if-let [xs (seq items)]
    (let [value (first xs)]
      (option/some
       (first
        (reduce (fn [[best best-key] item]
                  (let [k (key-fn item)]
                    (if (better? (compare k best-key)) [item k] [best best-key])))
                [value (key-fn value)] (rest xs)))))
    (option/none)))

(defn try-min-by [key-fn items] (try-extreme-by neg? key-fn items))
(defn try-max-by [key-fn items] (try-extreme-by pos? key-fn items))

(defn try-average-by [f items]
  (let [[total n] (reduce (fn [[total n] item] [(+ total (f item)) (inc n)])
                          [0 0] items)]
    (if (zero? n) (option/none) (option/some (/ (double total) n)))))

(defn try-average [items] (try-average-by identity items))
