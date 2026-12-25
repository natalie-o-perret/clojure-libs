(ns clojure-libs.functionalish.taskseq-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.functionalish.taskseq :as t]))

(defn- counted-source [pulls values]
  (fn [_ yield!]
    (loop [xs (seq values)]
      (when xs
        (swap! pulls inc)
        (when (yield! (first xs)) (recur (next xs)))))
    nil))

(deftest task-pipelines-are-lazy-reusable-and-ordered
  (let [mapped (atom 0)
        pipeline (-> (t/from-seq (range 1 10))
                     (t/map-async (fn [_ value] (swap! mapped inc) (* value 2)))
                     (t/filter-async (fn [_ value] (zero? (mod value 4))))
                     (t/take 2))]
    (is (zero? @mapped))
    (dotimes [_ 2]
      (is (= {:values [4 8] :error nil} (t/to-vector pipeline))))
    (is (= 8 @mapped))))

(deftest task-values-include-nil-and-false
  (is (= {:values [nil false 0] :error nil} (t/to-vector (t/from-seq [nil false 0]))))
  (is (= {:values [false] :error nil}
         (t/to-vector (t/filter-async (t/from-seq [nil false true]) (fn [_ x] (false? x)))))))

(deftest take-does-not-pull-an-extra-value
  (let [pulls (atom 0)]
    (is (= {:values [1 2] :error nil}
           (t/to-vector (t/take (counted-source pulls (range 1 10)) 2))))
    (is (= 2 @pulls)))
  (doseq [n [-1 0]]
    (let [pulls (atom 0)]
      (is (= {:values [] :error nil} (t/to-vector (t/take (counted-source pulls [1 2]) n))))
      (is (zero? @pulls)))))

(deftest sequential-errors-preserve-partial-values
  (let [error (ex-info "map failed" {})
        calls (atom [])
        pipeline (t/map-async (t/from-seq [1 2 3 4 5])
                              (fn [_ x]
                                (swap! calls conj x)
                                (if (= x 3) (throw error) (* 10 x))))
        got (t/to-vector pipeline)]
    (is (= [10 20] (:values got)))
    (is (identical? error (:error got)))
    (is (= [1 2 3] @calls)))
  (let [error (ex-info "filter failed" {})
        got (t/to-vector (t/filter-async (t/from-seq [1 2 3 4])
                                         (fn [_ x] (if (= 3 x) (throw error) (even? x)))))]
    (is (= [2] (:values got)))
    (is (identical? error (:error got))))
  (let [error (ex-info "action failed" {})
        pulls (atom 0)]
    (is (identical? error
                    (t/for-each (counted-source pulls [1 2 3])
                                (fn [_ x] (when (= 2 x) (throw error))))))
    (is (= 2 @pulls))))

(deftest cancellation-stops-before-the-next-element
  (let [token (t/cancellation-token)
        pulls (atom 0)
        error (t/for-each (counted-source pulls [1 2 3]) token (fn [_ _] (t/cancel! token)))]
    (is (instance? java.util.concurrent.CancellationException error))
    (is (= 1 @pulls)))
  (let [token (t/cancellation-token)
        error (t/for-each (t/from-seq [1]) token (fn [_ _] (t/cancel! token)))]
    (is (identical? (t/cancellation-cause token) error)))
  (let [token (t/cancellation-token)
        cause (ex-info "deadline" {})
        pulls (atom 0)]
    (is (identical? cause (t/cancel! token cause)))
    (is (identical? cause (t/cancel! token (ex-info "later" {}))))
    (is (= {:values [] :error cause} (t/to-vector (counted-source pulls [1]) token)))
    (is (= {:values [] :error cause} (t/to-vector (t/take (counted-source pulls [1]) 0) token)))
    (is (zero? @pulls)))
  (is (thrown? IllegalArgumentException (t/cancel! (t/cancellation-token) nil))))

(deftest cancellation-within-map-does-not-emit-the-mapped-value
  (let [token (t/cancellation-token)
        pipeline (t/map-async (t/from-seq [1 2]) (fn [_ _] (t/cancel! token) :discard))
        got (t/to-vector pipeline token)]
    (is (= [] (:values got)))
    (is (identical? (t/cancellation-cause token) (:error got)))))

(deftest source-and-cleanup-errors-are-kept
  (let [operation (ex-info "operation failed" {})
        cleanup (ex-info "cleanup failed" {})
        source (fn [_ yield!] (yield! 1) cleanup)
        error (:error (t/to-vector (t/map-async source (fn [_ _] (throw operation)))))]
    (is (= [operation cleanup] (t/error-causes error)))
    (is (identical? operation (ex-cause error)))
    (is (= [cleanup] (vec (.getSuppressed ^Throwable error)))))
  (let [operation (ex-info "operation failed" {})
        cleanup (ex-info "cleanup failed" {})
        token (t/cancellation-token)
        cause (ex-info "cancelled" {})
        source (fn [_ yield!] (yield! 1) (t/cancel! token cause) (throw cleanup))
        error (t/for-each source token (fn [_ _] (throw operation)))]
    (is (= [operation cleanup cause] (t/error-causes error))))
  (let [source-error (ex-info "source failed" {})
        got (t/to-vector (fn [_ yield!] (yield! nil) source-error))]
    (is (= [nil] (:values got)))
    (is (identical? source-error (:error got))))
  (doseq [invalid [:bad-return false]]
    (is (instance? IllegalArgumentException (:error (t/to-vector (fn [_ _] invalid)))))))

(deftest empty-and-cleanup-cancellation-is-returned
  (doseq [emit? [false true]]
    (let [token (t/cancellation-token)
          source (fn [_ yield!] (when emit? (yield! 1)) (t/cancel! token) nil)
          got (t/to-vector source token)]
      (is (= (if emit? [1] []) (:values got)))
      (is (identical? (t/cancellation-cause token) (:error got))))))

(deftest custom-source-cleanup-runs-on-early-stop
  (let [closed? (atom false)
        source (fn [_ yield!]
                 (try (yield! 1) nil
                      (finally (reset! closed? true))))]
    (is (= {:values [1] :error nil} (t/to-vector (t/take source 1))))
    (is @closed?)))

(deftest tasks-preserve-interruption-and-do-not-catch-jvm-errors
  (is (thrown? AssertionError
               (t/for-each (t/from-seq [1]) (fn [_ _] (throw (AssertionError. "fatal"))))))
  (let [[error interrupted?]
        (try
          (let [error (t/for-each (t/from-seq [1]) (fn [_ _] (throw (InterruptedException. "stop"))))]
            [error (.isInterrupted (Thread/currentThread))])
          (finally (Thread/interrupted)))]
    (is (instance? InterruptedException error))
    (is interrupted?)))
