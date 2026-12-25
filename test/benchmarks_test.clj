(ns benchmarks-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [benchmark-report :as report]
            [benchmarks :as benchmarks]))

(deftest fixtures-are-validated-and-reusable
  (is (= #{"json-decode" "json-stream" "yaml-format" "irc-parse" "bencode-decode" "task-pipeline"}
         (set (keys benchmarks/cases))))
  (doseq [[name {:keys [valid?]}] benchmarks/cases
          :let [run (benchmarks/operation name)]
          _ (range 2)]
    (is (valid? (run))))
  (is (thrown? clojure.lang.ExceptionInfo (benchmarks/operation "missing")))
  (with-redefs [benchmarks/cases {"broken" {:run (constantly nil) :valid? some?}}]
    (is (thrown? clojure.lang.ExceptionInfo (benchmarks/operation "broken")))))

(def result
  {:params {:operation "json-decode"} :mode "avgt" :jmhVersion "1.37" :jdkVersion "21"
   :forks 1 :threads 1
   :primaryMetric {:score 10.0 :scoreError 0.5 :scoreUnit "us/op"}
   :secondaryMetrics {:gc.alloc.rate.norm {:score 100.0 :scoreUnit "B/op"}}})

(deftest reports-compare-time-and-allocation-without-locale-surprises
  (let [head (-> result (assoc-in [:primaryMetric :score] 8.0)
                 (assoc-in [:secondaryMetrics :gc.alloc.rate.norm :score] 80.0))
        text (report/render [result] [head])]
    (is (str/includes? text "10.000 +/- 0.500 | 8.000 +/- 0.500 | -20.0% | 100.0 | 80.0"))
    (is (str/includes? text "informational"))
    (is (not (str/includes? (report/render [result] [(assoc-in result [:primaryMetric :scoreError] "NaN")]) "NaN")))))

(deftest reports-reject-incomparable-or-malformed-results
  (doseq [head [[] [result result]
                [(assoc-in result [:params :operation] "other")]
                [(assoc result :jdkVersion "25")]
                [(assoc result :mode "thrpt")]
                [(assoc-in result [:primaryMetric :scoreUnit] "ns/op")]
                [(assoc-in result [:primaryMetric :score] 0)]
                [(assoc-in result [:primaryMetric :score] Double/NaN)]
                [(assoc result :secondaryMetrics {})]]]
    (is (thrown? clojure.lang.ExceptionInfo (report/render [result] head))))
  (is (thrown? clojure.lang.ExceptionInfo (report/render [] []))))
