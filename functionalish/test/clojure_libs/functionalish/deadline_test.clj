(ns clojure-libs.functionalish.deadline-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.functionalish.pseq :as p]
            [clojure-libs.functionalish.taskseq :as t])
  (:import [java.time Duration Instant]
           [java.util.concurrent CountDownLatch TimeUnit TimeoutException]))

(defn- with-clock [f]
  (let [clock (atom 0)]
    (with-redefs-fn {#'t/nano-time #(deref clock)} #(f clock))))

(deftest deadline-input-validation
  (doseq [invalid [nil false 5 "soon" {}]]
    (is (thrown-with-msg? IllegalArgumentException #"Instant or Duration"
                          (t/cancellation-token invalid))))
  (is (nil? (t/cancellation-cause nil)))
  (let [token (t/cancellation-token)]
    (is (instance? clojure.lang.Atom token))
    (is (nil? @token))
    (is (nil? (t/cancellation-cause token)))))

(deftest expired-deadlines-do-not-consume-input
  (doseq [deadline [Duration/ZERO (Duration/ofNanos -1)
                    (Duration/ofSeconds Long/MIN_VALUE) Instant/EPOCH Instant/MIN]]
    (let [pulls (atom 0)
          calls (atom 0)
          token (t/cancellation-token deadline)
          source (t/from-seq (lazy-seq (swap! pulls inc) (list nil false)))
          pipeline (t/map-async source (fn [_ value] (swap! calls inc) value))]
      (is (nil? @token))
      (is (zero? @pulls))
      (is (zero? @calls))
      (let [got (t/to-vector pipeline token)
            cause (t/cancellation-cause token)]
        (is (= [] (:values got)))
        (is (instance? TimeoutException cause))
        (is (= "taskseq: deadline exceeded" (ex-message cause)))
        (is (identical? cause (:error got)))
        (is (identical? cause @token))
        (is (identical? cause (t/cancellation-cause token)))
        (is (identical? cause (try (t/check-cancelled! token) (catch TimeoutException e e))))
        (is (= {:values [] :error cause} (t/to-vector (t/take source 0) token))))
      (is (zero? @pulls))
      (is (zero? @calls)))))

(deftest future-duration-and-reusable-pipelines
  (with-clock
    (fn [clock]
      (let [calls (atom 0)
            pipeline (-> (t/from-seq [nil false])
                         (t/map-async (fn [_ value] (swap! calls inc) value)))
            token (t/cancellation-token (Duration/ofNanos 10))]
        (is (zero? @calls))
        (is (nil? (t/cancellation-cause token)))
        (reset! clock 9)
        (is (= {:values [nil false] :error nil} (t/to-vector pipeline token)))
        (is (= 2 @calls))
        (reset! clock 10)
        (let [cause (t/cancellation-cause token)]
          (is (instance? TimeoutException cause))
          (is (= {:values [] :error cause} (t/to-vector pipeline token))))
        (is (= 2 @calls))
        (let [fresh-token (t/cancellation-token (Duration/ofNanos 10))]
          (is (= {:values [nil false] :error nil} (t/to-vector pipeline fresh-token))))
        (is (= 4 @calls))))))

(deftest absolute-and-very-distant-deadlines
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (.plusSeconds (Instant/now) 3600))]
        (is (nil? (t/cancellation-cause token)))
        (reset! clock 3601000000000)
        (is (instance? TimeoutException (t/cancellation-cause token))))
      (doseq [deadline [Instant/MAX (Duration/ofSeconds Long/MAX_VALUE)]]
        (let [token (t/cancellation-token deadline)]
          (is (nil? (t/cancellation-cause token)))
          (is (= {:values [false] :error nil} (t/to-vector (t/from-seq [false]) token))))))))

(deftest monotonic-clock-wraparound
  (with-clock
    (fn [clock]
      (let [started (dec Long/MAX_VALUE)]
        (reset! clock started)
        (let [token (t/cancellation-token (Duration/ofNanos 5))]
          (reset! clock (unchecked-add (long started) 4))
          (is (nil? (t/cancellation-cause token)))
          (reset! clock (unchecked-add (long started) 5))
          (is (instance? TimeoutException (t/cancellation-cause token))))))))

(deftest manual-cancellation-and-deadline-precedence
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            manual (ex-info "manually stopped" {})]
        (reset! clock 9)
        (is (identical? manual (t/cancel! token manual)))
        (reset! clock 10)
        (is (identical? manual (t/cancellation-cause token)))
        (is (identical? manual (t/cancel! token))))
      (doseq [observe-first? [false true]]
        (reset! clock 0)
        (let [token (t/cancellation-token (Duration/ofNanos 10))
              manual (ex-info "too late" {})]
          (reset! clock 10)
          (let [cause (if observe-first?
                        (t/cancellation-cause token)
                        (t/cancel! token manual))]
            (is (instance? TimeoutException cause))
            (is (identical? cause (t/cancel! token manual)))
            (is (identical? cause (t/cancellation-cause token)))))))))

(deftest concurrent-observers-share-the-original-deadline-cause
  (let [token (t/cancellation-token Duration/ZERO)
        jobs (mapv (fn [_] (future (t/cancellation-cause token))) (range 8))
        causes (mapv deref jobs)]
    (is (instance? TimeoutException (first causes)))
    (is (every? #(identical? (first causes) %) causes))))

(deftest expiry-within-a-pipeline-keeps-only-prior-values
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            pulled (atom [])
            mapped (atom [])
            closed? (atom false)
            source (fn [_ yield!]
                     (try
                       (loop [xs (seq [nil false :expire :after])]
                         (when xs
                           (swap! pulled conj (first xs))
                           (when (yield! (first xs)) (recur (next xs)))))
                       nil
                       (finally (reset! closed? true))))
            pipeline (-> source
                         (t/map-async (fn [_ value]
                                        (swap! mapped conj value)
                                        (when (= :expire value) (reset! clock 10))
                                        value))
                         (t/filter-async (fn [_ _] true))
                         (t/take 4))]
        (is (= [] @pulled))
        (is (= [] @mapped))
        (is (not @closed?))
        (let [got (t/to-vector pipeline token)]
          (is (= [nil false] (:values got)))
          (is (identical? (t/cancellation-cause token) (:error got)))
          (is (instance? TimeoutException (:error got))))
        (is (= [nil false :expire] @pulled))
        (is (= [nil false :expire] @mapped))
        (is @closed?)))))

(deftest expiry-on-the-final-element-or-during-cleanup-is-returned
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            error (t/for-each (t/from-seq [false]) token (fn [_ _] (reset! clock 10)))]
        (is (instance? TimeoutException error))
        (is (identical? (t/cancellation-cause token) error)))
      (doseq [emit? [false true]]
        (reset! clock 0)
        (let [token (t/cancellation-token (Duration/ofNanos 10))
              source (fn [_ yield!]
                       (when emit? (yield! nil))
                       (reset! clock 10)
                       nil)
              got (t/to-vector source token)]
          (is (= (if emit? [nil] []) (:values got)))
          (is (instance? TimeoutException (:error got)))
          (is (identical? (t/cancellation-cause token) (:error got))))))))

(deftest deadline-and-operation-and-cleanup-errors-are-joined
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            operation (ex-info "operation failed" {})
            cleanup (ex-info "cleanup failed" {})
            source (fn [_ yield!] (yield! nil) (reset! clock 10) cleanup)
            got (t/to-vector (t/map-async source (fn [_ _] (throw operation))) token)
            cause (t/cancellation-cause token)]
        (is (= [] (:values got)))
        (is (instance? TimeoutException cause))
        (is (= [operation cleanup cause] (t/error-causes (:error got))))
        (is (identical? operation (ex-cause (:error got))))
        (is (= [cleanup cause] (vec (.getSuppressed ^Throwable (:error got)))))))))

(deftest parallel-deadlines-reject-expired-input-before-pulling
  (doseq [deadline [Duration/ZERO Instant/EPOCH]]
    (let [token (t/cancellation-token deadline)
          pulls (atom 0)
          calls (atom 0)
          items (lazy-seq (swap! pulls inc) (list nil false))
          caught (try
                   (p/map (fn [value] (swap! calls inc) value) items {:cancel-token token})
                   (catch Exception e e))]
      (is (instance? TimeoutException caught))
      (is (identical? (t/cancellation-cause token) caught))
      (is (zero? @pulls))
      (is (zero? @calls))))
  (let [token (t/cancellation-token (Duration/ofHours 1))]
    (is (= [nil false :last] (p/map identity [nil false :last] {:workers 2 :cancel-token token})))
    (is (nil? (t/cancellation-cause token)))))

(deftest expiry-stops-the-next-parallel-callback
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            calls (atom [])
            caught (try
                     (p/map (fn [value]
                              (swap! calls conj value)
                              (when (= :expire value) (reset! clock 10))
                              value)
                            [:first :expire :after] {:workers 1 :cancel-token token})
                     (catch Exception e e))]
        (is (instance? TimeoutException caught))
        (is (identical? (t/cancellation-cause token) caught))
        (is (= [:first :expire] @calls))))))

(deftest parallel-expiry-interrupts-outstanding-workers-and-runs-cleanup
  (with-clock
    (fn [clock]
      (let [token (t/cancellation-token (Duration/ofNanos 10))
            started (CountDownLatch. 1)
            blocked (CountDownLatch. 1)
            interrupted (CountDownLatch. 1)
            closed (CountDownLatch. 1)]
        (try
          (let [caught
                (try
                  (p/map (fn [value]
                           (if (zero? value)
                             (try
                               (.countDown started)
                               (.await blocked 5 TimeUnit/SECONDS)
                               (catch InterruptedException e
                                 (.countDown interrupted)
                                 (throw e))
                               (finally (.countDown closed)))
                             (do
                               (when-not (.await started 5 TimeUnit/SECONDS)
                                 (throw (ex-info "Other worker did not start" {})))
                               (reset! clock 10)))
                           value)
                         [0 1] {:workers 2 :cancel-token token})
                  (catch Exception e e))]
            (is (instance? TimeoutException caught))
            (is (identical? (t/cancellation-cause token) caught))
            (is (.await interrupted 5 TimeUnit/SECONDS))
            (is (.await closed 5 TimeUnit/SECONDS)))
          (finally (.countDown blocked)))))))
