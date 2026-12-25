(ns clojure-libs.functionalish.pseq-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.functionalish.option :as o]
            [clojure-libs.functionalish.pseq :as p]
            [clojure-libs.functionalish.taskseq :as t])
  (:import [java.util.concurrent CountDownLatch CyclicBarrier TimeUnit]))

(deftest parallel-transforms-keep-order-and-presence
  (doseq [workers [1 2 7 30 0 -1]]
    (let [opts {:workers workers}]
      (is (= (mapv #(* 2 %) (range 20)) (p/map #(* 2 %) (range 20) opts)))
      (is (= (vec (filter even? (range 20))) (p/filter even? (range 20) opts)))
      (is (= [1 -1 2 -2 3 -3] (p/collect #(list % (- %)) [1 2 3] opts)))
      (is (= [nil false 3] (p/choose identity [(o/some nil) (o/none) (o/some false) (o/some 3)] opts)))))
  (is (= [nil false] (p/map identity [nil false])))
  (is (= [] (p/map identity [])))
  (is (= [] (p/filter identity [])))
  (is (= [] (p/collect vector [])))
  (is (= [] (p/choose o/some [])))
  (is (thrown? IllegalArgumentException (p/map identity [1] {:workers 1.5}))))

(deftest bounded-concurrency-and-ordered-results
  (let [active (atom 0)
        peak (atom 0)
        barrier (CyclicBarrier. 3)
        result (p/map (fn [x]
                        (swap! peak max (swap! active inc))
                        (try
                          (.await barrier 5 TimeUnit/SECONDS)
                          (- x)
                          (finally (swap! active dec))))
                      (range 12) {:workers 3})]
    (is (= (mapv - (range 12)) result))
    (is (= 3 @peak))
    (is (zero? @active)))
  (let [later-finished (CountDownLatch. 1)]
    (is (= [0 1]
           (p/map (fn [x]
                    (if (zero? x)
                      (when-not (.await later-finished 5 TimeUnit/SECONDS)
                        (throw (ex-info "Other worker did not run" {})))
                      (.countDown later-finished))
                    x) [0 1] {:workers 2})))))

(deftest parallel-terminal-operations
  (let [opts {:workers 3}
        values [1 2 3 4 5 6]]
    (is (= (o/some 21) (p/reduce + values opts)))
    (is (= (o/some "abcde") (p/reduce str ["a" "b" "c" "d" "e"] opts)))
    (is (= (o/some nil) (p/reduce (fn [_ x] x) [nil] opts)))
    (is (= (o/none) (p/reduce + [] opts)))
    (is (= {true [2 4 6] false [1 3 5]} (p/group-by even? values opts)))
    (is (= {true 3 false 3} (p/count-by-key even? values opts)))
    (is (= [[2 4 6] [1 3 5]] (p/partition even? values opts)))
    (is (= [[nil] [false]] (p/partition nil? [nil false] opts)))
    (is (= 21 (p/sum values opts)))
    (is (= 42 (p/sum-by #(* 2 %) values opts)))
    (is (p/exists? even? values opts))
    (is (not (p/exists? neg? values opts)))
    (is (p/for-all? pos? values opts))
    (is (not (p/for-all? odd? values opts)))
    (let [visited (atom #{})]
      (is (nil? (p/for-each #(swap! visited conj %) values opts)))
      (is (= (set values) @visited))))
  (is (= {} (p/group-by identity [])))
  (is (= {} (p/count-by-key identity [])))
  (is (= [[] []] (p/partition identity [])))
  (is (= 0 (p/sum [])))
  (is (= 0 (p/sum-by identity [])))
  (is (not (p/exists? identity [])))
  (is (p/for-all? identity [])))

(deftest parallel-predicates-short-circuit
  (let [calls (atom 0)]
    (is (p/exists? (fn [x] (swap! calls inc) (zero? x)) (range 100) {:workers 1}))
    (is (= 1 @calls)))
  (let [calls (atom 0)]
    (is (not (p/for-all? (fn [x] (swap! calls inc) (pos? x)) (range 100) {:workers 1})))
    (is (= 1 @calls))))

(deftest parallel-mixed-pipeline-matches-sequential-results
  (let [items (range 200)]
    (is (= (->> items (filter even?) (sort >) (mapv str))
           (p/map str (sort > (p/filter even? items {:workers 4})) {:workers 4}))))
  (is (= (vec (filter #(zero? (mod % 7)) (range 10000)))
         (p/filter #(zero? (mod % 7)) (range 10000) {:workers 8})))
  (is (= (group-by #(mod % 10) (range 1000))
         (p/group-by #(mod % 10) (range 1000) {:workers 4}))))

(deftest worker-errors-cancel-other-workers
  (let [started (CountDownLatch. 1)
        interrupted (CountDownLatch. 1)
        error (ex-info "worker failed" {})
        caught (try
                 (p/map (fn [x]
                          (if (zero? x)
                            (try
                              (.countDown started)
                              (.await (CountDownLatch. 1) 10 TimeUnit/SECONDS)
                              :unexpected
                              (catch InterruptedException e
                                (.countDown interrupted)
                                (throw e)))
                            (do
                              (when-not (.await started 5 TimeUnit/SECONDS)
                                (throw (ex-info "Other worker did not start" {})))
                              (throw error))))
                        [0 1] {:workers 2})
                 nil
                 (catch Exception e e))]
    (is (identical? error caught))
    (is (.await interrupted 5 TimeUnit/SECONDS))))

(deftest explicit-cancellation
  (let [token (t/cancellation-token)
        calls (atom 0)
        cause (t/cancel! token)]
    (is (identical? cause
                    (try (p/map (fn [_] (swap! calls inc)) [1] {:cancel-token token})
                         (catch Exception e e))))
    (is (zero? @calls)))
  (let [token (t/cancellation-token)
        cause (ex-info "deadline" {})
        calls (atom 0)]
    (is (identical? cause
                    (try
                      (p/map (fn [x] (swap! calls inc) (t/cancel! token cause) x)
                             (range 100) {:workers 1 :cancel-token token})
                      (catch Exception e e))))
    (is (= 1 @calls)))
  (let [token (t/cancellation-token)
        started (CountDownLatch. 1)
        interrupted (CountDownLatch. 1)
        job (future
              (try
                (p/map (fn [_]
                         (.countDown started)
                         (try (.await (CountDownLatch. 1) 10 TimeUnit/SECONDS)
                              (catch InterruptedException e
                                (.countDown interrupted)
                                (throw e))))
                       [1] {:workers 1 :cancel-token token})
                (catch Exception e e)))]
    (try
      (is (.await started 5 TimeUnit/SECONDS))
      (let [cause (t/cancel! token)]
        (is (identical? cause (deref job 5000 :timeout))))
      (is (.await interrupted 5 TimeUnit/SECONDS))
      (finally (future-cancel job)))))
