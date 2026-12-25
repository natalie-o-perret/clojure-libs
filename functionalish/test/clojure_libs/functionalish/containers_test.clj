(ns clojure-libs.functionalish.containers-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure-libs.functionalish.option :as o]
            [clojure-libs.functionalish.result :as r]
            [clojure-libs.functionalish.validation :as v]))

(defn- unexpected [& _] (throw (AssertionError. "Unexpected callback")))

(deftest explicit-option-presence
  (doseq [value [nil false 0 "" [] {}]]
    (let [option (o/some value)]
      (is (o/some? option))
      (is (not (o/none? option)))
      (is (= value (o/unwrap option)))
      (is (= value (o/unwrap-or option :fallback)))
      (is (= value (o/unwrap-or-else option unexpected)))
      (is (= [value] (o/to-vector option)))
      (is (o/contains? option value))))
  (let [none (o/none)]
    (is (o/none? none))
    (is (not (o/some? none)))
    (is (= [] (o/to-vector none)))
    (is (= :fallback (o/unwrap-or none :fallback)))
    (is (= :fallback (o/unwrap-or-else none (constantly :fallback))))
    (is (not (o/contains? none nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"None" (o/unwrap none)))))

(deftest option-pipelines-and-short-circuit
  (is (= (o/some "6") (-> (o/some 2) (o/map #(* 3 %)) (o/map str))))
  (is (= (o/some 4) (o/bind (o/some 2) #(o/some (* 2 %)))))
  (is (o/none? (o/bind (o/some 2) (constantly (o/none)))))
  (is (= (o/none) (-> (o/none) (o/map unexpected) (o/bind unexpected) (o/filter unexpected))))
  (is (= (o/some false) (o/filter (o/some false) false?)))
  (is (o/none? (o/filter (o/some 3) even?)))
  (is (= (o/some 3) (o/or-else (o/some 3) unexpected)))
  (is (= (o/some 3) (o/or-else (o/none) #(o/some 3))))
  (is (= (o/some nil) (o/flatten (o/some (o/some nil)))))
  (is (= (o/none) (o/flatten (o/some (o/none)))))
  (is (= (o/none) (o/flatten (o/none))))
  (is (= (o/some [nil false]) (o/zip (o/some nil) (o/some false))))
  (is (= (o/some 5) (o/zip-with (o/some 2) (o/some 3) +)))
  (doseq [[a b] [[(o/none) (o/some 1)] [(o/some 1) (o/none)]]]
    (is (o/none? (o/zip-with a b unexpected))))
  (let [events (atom [])
        value (o/some nil)]
    (is (identical? value (-> value (o/tee #(swap! events conj %)) (o/tee-none unexpected))))
    (is (= [nil] @events))
    (is (= (o/none) (-> (o/none) (o/tee unexpected) (o/tee-none #(swap! events conj :none)))))
    (is (= [nil :none] @events))))

(deftest result-values-and-errors-can-be-nil-or-false
  (doseq [value [nil false 0 :value]]
    (let [ok (r/ok value)
          err (r/err value)]
      (is (r/ok? ok))
      (is (r/err? err))
      (is (= value (r/unwrap ok)))
      (is (= value (r/unwrap-err err)))
      (is (= value (r/unwrap-or ok :fallback)))
      (is (= value (r/unwrap-or-else ok unexpected)))
      (is (= :fallback (r/unwrap-or err :fallback)))
      (is (= [value] (r/unwrap-or-else err vector)))
      (is (= (o/some value) (r/to-option ok)))
      (is (= (o/none) (r/to-option err)))
      (is (= ok (r/from-option (o/some value) :missing)))
      (is (r/contains? ok value))
      (is (not (r/contains? err value)))))
  (is (= (r/err :missing) (r/from-option (o/none) :missing)))
  (is (thrown? clojure.lang.ExceptionInfo (r/unwrap (r/err :bad))))
  (is (thrown? clojure.lang.ExceptionInfo (r/unwrap-err (r/ok :good)))))

(deftest result-transformations
  (is (= (r/ok "4") (-> (r/ok 2) (r/map #(* 2 %)) (r/bind #(r/ok (str %))))))
  (is (= (r/err :bad) (-> (r/err :bad) (r/map unexpected) (r/bind unexpected))))
  (is (= (r/err "bad") (r/map-err (r/err :bad) name)))
  (is (= (r/ok nil) (r/map-err (r/ok nil) unexpected)))
  (is (= (r/ok 2) (r/or-else (r/ok 2) unexpected)))
  (is (= (r/ok :bad) (r/or-else (r/err :bad) r/ok)))
  (is (= (r/ok false) (r/flatten (r/ok (r/ok false)))))
  (is (= (r/err :bad) (r/flatten (r/ok (r/err :bad)))))
  (is (= (r/err :bad) (r/flatten (r/err :bad))))
  (is (= (r/ok [nil false]) (r/zip (r/ok nil) (r/ok false))))
  (is (= (r/err :first) (r/zip-with (r/err :first) (r/err :second) unexpected)))
  (is (= (r/err :second) (r/zip-with (r/ok 1) (r/err :second) unexpected)))
  (is (= (r/ok 3) (r/zip-with (r/ok 1) (r/ok 2) +)))
  (let [events (atom [])
        ok (r/ok false)
        err (r/err nil)]
    (is (identical? ok (-> ok (r/tee #(swap! events conj [:ok %])) (r/tee-err unexpected))))
    (is (identical? err (-> err (r/tee unexpected) (r/tee-err #(swap! events conj [:err %])))))
    (is (= [[:ok false] [:err nil]] @events))))

(deftest result-try-and-traversal
  (is (= (r/ok false) (r/try-call (constantly false))))
  (is (= (r/ok 3) (r/try-call + 1 2)))
  (let [cause (ex-info "bad input" {:input :bad})
        error (r/unwrap-err (r/try-call #(throw cause)))]
    (is (= "result.Try: bad input" (ex-message error)))
    (is (identical? cause (ex-cause error))))
  (is (= (r/ok []) (r/sequence [])))
  (is (= (r/ok [nil false 3]) (r/sequence [(r/ok nil) (r/ok false) (r/ok 3)])))
  (is (= (r/err nil) (r/sequence [(r/ok 1) (r/err nil) (r/err :later)])))
  (let [calls (atom [])]
    (is (= (r/err :odd)
           (r/traverse (fn [n]
                         (swap! calls conj n)
                         (if (odd? n) (r/err :odd) (r/ok (/ n 2))))
                       [2 4 5 6 8])))
    (is (= [2 4 5] @calls))))

(deftest try-call-preserves-interruption-and-does-not-catch-jvm-errors
  (is (thrown? AssertionError (r/try-call #(throw (AssertionError. "fatal")))))
  (let [[error interrupted?]
        (try
          (r/try-call #(throw (InterruptedException. "stop")))
          [nil false]
          (catch InterruptedException e [e (.isInterrupted (Thread/currentThread))])
          (finally (Thread/interrupted)))]
    (is (instance? InterruptedException error))
    (is interrupted?)))

(deftest validation-basics-and-conversions
  (is (thrown? IllegalArgumentException (v/failure)))
  (doseq [value [nil false 0 ""]]
    (let [value-v (v/success value)]
      (is (v/success? value-v))
      (is (= value (v/unwrap value-v)))
      (is (= value (v/unwrap-or value-v :fallback)))
      (is (= value (v/unwrap-or-else value-v unexpected)))
      (is (= (r/ok value) (v/to-result value-v)))
      (is (= (o/some value) (v/to-option value-v)))
      (is (= value-v (v/from-result (r/ok value))))
      (is (= value-v (v/from-option (o/some value) :missing)))))
  (let [failure (v/failure nil false :bad)]
    (is (v/failure? failure))
    (is (= [nil false :bad] (v/unwrap-errors failure)))
    (is (= :fallback (v/unwrap-or failure :fallback)))
    (is (= 3 (v/unwrap-or-else failure count)))
    (is (= (r/err [nil false :bad]) (v/to-result failure)))
    (is (= (o/none) (v/to-option failure)))
    (is (thrown? clojure.lang.ExceptionInfo (v/unwrap failure))))
  (is (thrown? clojure.lang.ExceptionInfo (v/unwrap-errors (v/success nil))))
  (is (= (v/failure nil) (v/from-result (r/err nil))))
  (is (= (v/failure :missing) (v/from-option (o/none) :missing))))

(deftest validation-mapping-and-bind
  (is (= (v/success 6) (v/map (v/success 3) #(* 2 %))))
  (is (= (v/failure :bad) (v/map (v/failure :bad) unexpected)))
  (is (= (v/failure "bad" "worse") (v/map-error (v/failure :bad :worse) name)))
  (is (= (v/success false) (v/map-error (v/success false) unexpected)))
  (is (= (v/success 6) (v/bind (v/success 3) #(v/success (* 2 %)))))
  (is (= (v/failure :odd) (v/bind (v/success 3) (constantly (v/failure :odd)))))
  (is (= (v/failure :bad) (v/bind (v/failure :bad) unexpected))))

(deftest validation-accumulates-in-input-order
  (is (= (v/success 42) (v/apply (v/success #(* 2 %)) (v/success 21))))
  (is (= (v/failure :function :value)
         (v/apply (v/failure :function) (v/failure :value))))
  (is (= (v/failure :function) (v/apply (v/failure :function) (v/success 1))))
  (is (= (v/failure :value) (v/apply (v/success unexpected) (v/failure :value))))
  (testing "mapn covers upstream Map2, Map3, Map4 and Map5"
    (doseq [n (range 2 6)]
      (is (= (v/success (vec (range n))) (apply v/mapn vector (map v/success (range n)))))
      (is (= (v/failure :a :b :c)
             (v/mapn unexpected (v/failure :a) (v/success nil) (v/failure :b :c))))))
  (is (= (v/success []) (v/sequence [])))
  (is (= (v/success [nil false]) (v/sequence [(v/success nil) (v/success false)])))
  (is (= (v/failure :a :b :c)
         (v/sequence [(v/failure :a) (v/success 2) (v/failure :b :c)])))
  (let [calls (atom [])]
    (is (= (v/failure 1 3)
           (v/traverse (fn [n]
                         (swap! calls conj n)
                         (if (odd? n) (v/failure n) (v/success n)))
                       [1 2 3 4])))
    (is (= [1 2 3 4] @calls))))
