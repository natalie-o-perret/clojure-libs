(ns benchmark-report
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.util Locale]))

(def settings [:benchmark :jmhVersion :jdkVersion :vmName :vmVersion :jvmArgs :forks :threads
               :warmupIterations :warmupTime :warmupBatchSize
               :measurementIterations :measurementTime :measurementBatchSize])

(defn- index-results [results]
  (when (empty? results) (throw (ex-info "Benchmark results are empty" {})))
  (reduce (fn [indexed result]
            (let [name (get-in result [:params :operation])
                  time (:primaryMetric result)
                  allocation (get-in result [:secondaryMetrics :gc.alloc.rate.norm])]
              (when-not (and (string? name) (re-matches #"[a-z-]+" name) (not (contains? indexed name))
                             (= "avgt" (:mode result)) (= "us/op" (:scoreUnit time))
                             (= "B/op" (:scoreUnit allocation))
                             (every? #(and (number? %) (Double/isFinite (double %))) [(:score time) (:score allocation)])
                             (pos? (:score time)) (not (neg? (:score allocation))))
                (throw (ex-info "Invalid or duplicate benchmark result" {:case name})))
              (assoc indexed name result))) (sorted-map) results))

(defn- fmt [pattern & values] (String/format Locale/ROOT pattern (to-array values)))

(defn- time-cell [metric]
  (str (fmt "%.3f" (double (:score metric)))
       (when (and (number? (:scoreError metric)) (Double/isFinite (double (:scoreError metric))))
         (fmt " +/- %.3f" (double (:scoreError metric))))))

(defn render [base head]
  (let [base (index-results base) head (index-results head)
        configuration (select-keys (first (vals head)) settings)]
    (when-not (and (= (set (keys base)) (set (keys head)))
                   (every? #(= configuration (select-keys % settings)) (concat (vals base) (vals head))))
      (throw (ex-info "Benchmark cases or JVM/run settings differ" {})))
    (str "## JVM benchmarks\n\n"
         "JMH " (:jmhVersion configuration) ", JDK " (:jdkVersion configuration)
         ", " (:forks configuration) " fork(s), " (:threads configuration) " thread(s).\n\n"
         "| Case | Base us/op | Head us/op | Time change | Base B/op | Head B/op |\n"
         "| --- | ---: | ---: | ---: | ---: | ---: |\n"
         (str/join "\n"
                   (for [[name result] head
                         :let [previous (get base name) time (:primaryMetric result) old-time (:primaryMetric previous)]]
                     (str "| " name " | " (time-cell old-time) " | " (time-cell time) " | "
                          (fmt "%+.1f%%" (* 100.0 (dec (/ (:score time) (:score old-time))))) " | "
                          (fmt "%.1f" (double (get-in previous [:secondaryMetrics :gc.alloc.rate.norm :score]))) " | "
                          (fmt "%.1f" (double (get-in result [:secondaryMetrics :gc.alloc.rate.norm :score]))) " |")))
         "\n\nLower is better. +/- is JMH's 99.9% confidence-interval half-width.\n"
         "Base and head use the same head-defined fixtures on the same runner, sequentially.\n"
         "Shared-runner results are informational, not an automatic regression threshold.\n")))

(defn -main [& [base head & extra]]
  (when (or extra (nil? base) (nil? head))
    (throw (ex-info "Usage: clojure -M:bench-report base.json head.json" {})))
  (print (render (json/read-str (slurp base) :key-fn keyword)
                 (json/read-str (slurp head) :key-fn keyword))))
