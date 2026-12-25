(ns clojure-libs.data-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.data :as data]))

(deftest pre-order-and-stable-paths
  (let [value {"b" ["x" "y"] "a" {"d" 1 "c" 2}}
        calls (atom [])]
    (is (nil? (data/walk value #(swap! calls conj [%1 %2]))))
    (is (= [[] ["a"] ["a" "c"] ["a" "d"] ["b"] ["b" 0] ["b" 1]]
           (mapv first @calls)))
    (is (= value (second (first @calls))))))

(deftest post-order-and-persistent-transformation
  (let [original {"b" 1 "a" [2]}
        calls (atom [])
        result (data/transform original (fn [path value]
                                          (swap! calls conj path)
                                          (if (number? value) (* 10 value) value)))]
    (is (= [["a" 0] ["a"] ["b"] []] @calls))
    (is (= {"b" 10 "a" [20]} result))
    (is (= {"b" 1 "a" [2]} original))
    (is (= {"b" 10 "a" [30]} (assoc-in result ["a" 0] 30)))
    (is (= {"b" 1 "a" [2]} original))))

(deftest callback-exceptions-propagate-unchanged
  (let [failure (ex-info "stop" {})
        calls (atom 0)]
    (is (identical? failure
                    (try (data/walk {"a" 1 "b" 2}
                                    (fn [path _] (swap! calls inc) (when (= ["a"] path) (throw failure))))
                         (catch Exception e e))))
    (is (= 2 @calls))
    (is (identical? failure (try (data/transform [1] (fn [_ _] (throw failure)))
                                 (catch Exception e e))))))

(deftest shared-containers-are-visited-at-each-occurrence
  (let [shared {"x" [1]}
        calls (atom [])]
    (data/walk [shared shared] (fn [path _] (swap! calls conj path)))
    (is (= [[] [0] [0 "x"] [0 "x" 0] [1] [1 "x"] [1 "x" 0]] @calls))))

(deftest only-maps-and-vectors-are-descended
  (doseq [value [nil 1 "s" '(1 2) #{1 2} {} []]]
    (let [calls (atom [])]
      (data/walk value #(swap! calls conj [%1 %2]))
      (is (= [[[] value]] @calls))
      (is (= value (data/transform value (fn [_ v] v))))))
  (is (= [:a :z] (data/sorted-keys {:z 1 :a 2}))))
