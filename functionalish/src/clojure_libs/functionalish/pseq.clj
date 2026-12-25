(ns clojure-libs.functionalish.pseq
  "Eager bounded parallel operations on finite inputs. Result order follows input order."
  (:refer-clojure :exclude [map filter reduce group-by partition])
  (:require [clojure-libs.functionalish.option :as option]
            [clojure-libs.functionalish.seq :as seq-extra]
            [clojure-libs.functionalish.taskseq :as task])
  (:import [java.util.concurrent Callable ExecutorCompletionService Executors
            ExecutionException Future TimeUnit]))

(defn- worker-count [opts]
  (let [n (:workers opts)]
    (when (and (some? n) (not (integer? n)))
      (throw (IllegalArgumentException. "pseq: workers must be an integer")))
    (if (and n (pos? n)) n (.availableProcessors (Runtime/getRuntime)))))

(defn- checked [token f]
  (fn [& args]
    (task/check-cancelled! token)
    (let [value (apply f args)]
      (task/check-cancelled! token)
      value)))

(defn- run-chunks [f items opts]
  (let [token (:cancel-token opts)
        workers (worker-count opts)
        _ (task/check-cancelled! token)
        items (clojure.core/reduce (fn [out item]
                                     (task/check-cancelled! token)
                                     (conj out item)) [] items)
        chunks (seq-extra/split-into workers items)
        _ (task/check-cancelled! token)]
    (if (empty? chunks) []
        (let [pool (Executors/newFixedThreadPool (count chunks))
              completion (ExecutorCompletionService. pool)
              jobs (mapv (fn [i chunk]
                           (.submit completion
                                    ^Callable (bound-fn []
                                                (task/check-cancelled! token)
                                                [i (f chunk)])))
                         (range) chunks)]
          (try
            (loop [remaining (count jobs) results (vec (repeat (count jobs) nil))]
              (task/check-cancelled! token)
              (if (zero? remaining) results
                  (if-let [^Future job (.poll completion 25 TimeUnit/MILLISECONDS)]
                    (let [[i value] (.get job)]
                      (recur (dec remaining) (assoc results i value)))
                    (recur remaining results))))
            (catch ExecutionException e (throw (.getCause e)))
            (catch InterruptedException e
              (.interrupt (Thread/currentThread))
              (throw e))
            (finally
              (doseq [^Future job jobs] (.cancel job true))
              (.shutdownNow pool)))))))

(defn map
  ([f items] (map f items {}))
  ([f items opts]
   (let [f (checked (:cancel-token opts) f)]
     (into [] cat (run-chunks #(mapv f %) items opts)))))

(defn filter
  ([pred items] (filter pred items {}))
  ([pred items opts]
   (let [pred (checked (:cancel-token opts) pred)]
     (into [] cat (run-chunks #(into [] (clojure.core/filter pred) %) items opts)))))

(defn collect
  ([f items] (collect f items {}))
  ([f items opts] (into [] cat (map #(vec (f %)) items opts))))

(defn choose
  ([f items] (choose f items {}))
  ([f items opts] (into [] (mapcat option/to-vector) (map f items opts))))

(defn for-each
  ([f items] (for-each f items {}))
  ([f items opts]
   (let [f (checked (:cancel-token opts) f)]
     (run-chunks (fn [chunk] (doseq [item chunk] (f item))) items opts)
     nil)))

(defn reduce
  "Associative reduction, without requiring commutativity. Returns an Option."
  ([f items] (reduce f items {}))
  ([f items opts]
   (let [f (checked (:cancel-token opts) f)
         partials (run-chunks #(clojure.core/reduce f %) items opts)]
     (seq-extra/try-reduce f partials))))

(defn group-by
  ([key-fn items] (group-by key-fn items {}))
  ([key-fn items opts]
   (clojure.core/reduce (fn [groups [k value]] (update groups k (fnil conj []) value))
                        {} (map #(vector (key-fn %) %) items opts))))

(defn count-by-key
  ([key-fn items] (count-by-key key-fn items {}))
  ([key-fn items opts] (frequencies (map key-fn items opts))))

(defn partition
  ([pred items] (partition pred items {}))
  ([pred items opts]
   (clojure.core/reduce (fn [groups [keep? value]]
                          (update groups (if keep? 0 1) conj value))
                        [[] []] (map #(vector (pred %) %) items opts))))

(defn sum
  ([items] (sum items {}))
  ([items opts] (option/unwrap-or (reduce + items opts) 0)))

(defn sum-by
  ([f items] (sum-by f items {}))
  ([f items opts]
   (let [f (checked (:cancel-token opts) f)]
     (clojure.core/reduce + 0 (run-chunks #(transduce (clojure.core/map f) + 0 %) items opts)))))

(defn exists?
  "Cooperatively stop other chunks after a match. Already running predicates may finish."
  ([pred items] (exists? pred items {}))
  ([pred items opts]
   (let [found? (atom false)
         pred (checked (:cancel-token opts) pred)]
     (run-chunks
      (fn [chunk]
        (clojure.core/reduce (fn [_ item]
                               (cond @found? (reduced nil)
                                     (pred item) (do (reset! found? true) (reduced nil))
                                     :else nil))
                             nil chunk)) items opts)
     @found?)))

(defn for-all?
  ([pred items] (for-all? pred items {}))
  ([pred items opts] (not (exists? (complement pred) items opts))))
