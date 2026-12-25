(ns clojure-libs.functionalish.seq-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.functionalish.option :as o]
            [clojure-libs.functionalish.seq :as s]))

(deftest optional-searches-preserve-presence
  (is (= (o/some nil) (s/try-head [nil false])))
  (is (= (o/some false) (s/try-last [nil false])))
  (doseq [f [s/try-head s/try-last s/try-exactly-one]]
    (is (= (o/none) (f []))))
  (is (= (o/some false) (s/try-item 1 [nil false])))
  (is (= (o/none) (s/try-item -1 [nil])))
  (is (= (o/none) (s/try-item 3 [nil])))
  (is (= (o/some nil) (s/try-find nil? [false nil 3])))
  (is (= (o/some 1) (s/try-find-index nil? [false nil 3])))
  (is (= (o/some false) (s/try-find-back false? [false nil false])))
  (is (= (o/some 2) (s/try-find-index-back false? [false nil false])))
  (is (= (o/none) (s/try-find even? [1 3])))
  (is (= (o/none) (s/try-find-index-back even? [1 3])))
  (is (= (o/some nil) (s/try-exactly-one [nil])))
  (is (= (o/none) (s/try-exactly-one [nil false])))
  (is (= (o/none) (s/try-exactly-one (range)))))

(deftest choose-and-pick
  (is (= [nil false 2] (s/choose identity [(o/some nil) (o/none) (o/some false) (o/some 2)])))
  (is (= (o/none) (s/try-pick (constantly (o/none)) [1 2])))
  (let [calls (atom [])]
    (is (= (o/some false)
           (s/try-pick (fn [x]
                         (swap! calls conj x)
                         (if (= x 2) (o/some false) (o/none))) [1 2 3])))
    (is (= [1 2] @calls)))
  (let [calls (atom 0)
        xs (s/choose (fn [x] (swap! calls inc) (o/some x)) (iterate inc 0))]
    (is (zero? @calls))
    (is (= [0 1 2] (take 3 xs)))
    (is (= 3 @calls))))

(deftest folds-in-both-directions
  (is (= (o/some 10) (s/try-reduce + [1 2 3 4])))
  (is (= (o/none) (s/try-reduce + [])))
  (is (= (o/some nil) (s/try-reduce (fn [_ x] x) [nil])))
  (is (= (o/some -2) (s/try-reduce-back - [1 2 3 4])))
  (is (= (o/none) (s/try-reduce-back - [])))
  (is (= 2 (s/fold-back - 0 [1 2 3])))
  (is (= 7 (s/fold-back + 7 [])))
  (is (= [6 5 3 0] (s/scan-back + 0 [1 2 3])))
  (is (= [7] (s/scan-back + 7 [])))
  (is (= [[1 3 6] 6]
         (s/map-fold (fn [state value] (let [next (+ state value)] [next next])) 0 [1 2 3])))
  (is (= [[] false] (s/map-fold vector false []))))

(deftest indexed-editing
  (is (= [1 2 3] (s/insert-at 1 2 [1 3])))
  (is (= [1 2 3] (s/insert-at 2 3 [1 2])))
  (is (= [nil] (s/insert-at 0 nil [])))
  (doseq [index [-1 5]]
    (is (= [1 2] (s/insert-at index :new [1 2])))
    (is (= [1 2] (s/remove-at index [1 2])))
    (is (= [1 2] (s/update-at index :new [1 2]))))
  (is (= [1 3] (s/remove-at 1 [1 2 3])))
  (is (= [1 false 3] (s/update-at 1 false [1 2 3])))
  (is (= [:new 0 1] (take 3 (s/insert-at 0 :new (range)))))
  (is (= [0 2 3] (take 3 (s/remove-at 1 (range)))))
  (is (= [0 :new 2] (take 3 (s/update-at 1 :new (range)))))
  (is (= [3 nil false] (s/permute #(mod (+ % 2) 3) [false 3 nil])))
  (is (= [] (s/permute identity [])))
  (doseq [f [(constantly 0) (constantly -1) (constantly 2) (constantly 0.5)]]
    (is (thrown? clojure.lang.ExceptionInfo (s/permute f [1 2])))))

(deftest distinct-by-is-lazy-and-keeps-first-values
  (is (= [{:id nil :v 1} {:id false :v 2} {:id 1 :v 3}]
         (s/distinct-by :id [{:id nil :v 1} {:id false :v 2} {:id 1 :v 3}
                             {:id nil :v 4} {:id false :v 5}])))
  (is (= [0 1 2] (take 3 (s/distinct-by identity (mapcat #(vector % %) (range))))))
  (is (= [0] (s/distinct-by (constantly false) (range 100000)))))

(deftest balanced-chunks
  (is (= [[1 2] [3 4] [5]] (s/split-into 3 [1 2 3 4 5])))
  (is (= [[1] [2]] (s/split-into 10 [1 2])))
  (is (= [[1 2]] (s/split-into 1 [1 2])))
  (doseq [n [-1 0 1 3]] (is (= [] (s/split-into n []))))
  (is (= [] (s/split-into 0 [1 2])))
  (doseq [n (range 1 8) length (range 0 15)]
    (let [chunks (s/split-into n (range length))]
      (is (= (vec (range length)) (into [] cat chunks)))
      (is (<= (count chunks) n))
      (when (seq chunks)
        (is (<= (- (apply max (map count chunks)) (apply min (map count chunks))) 1))))))

(deftest ragged-transpose
  (is (= [[1 3] [2 4]] (s/transpose [[1 2] [3 4]])))
  (is (= [[nil false 4] [2 5] [6]] (s/transpose [[nil 2] [] [false] [4 5 6]])))
  (is (= [] (s/transpose [])))
  (is (= [] (s/transpose [[] []]))))

(deftest unfold-is-lazy
  (let [calls (atom 0)
        fibs (s/unfold (fn [[a b]]
                         (swap! calls inc)
                         (if (> a 8) (o/none) (o/some [a [b (+ a b)]]))) [0 1])]
    (is (zero? @calls))
    (is (= [0 1 1 2 3 5 8] (vec fibs)))
    (is (= 8 @calls)))
  (is (= [nil false]
         (s/unfold (fn [n] (case n 0 (o/some [nil 1]) 1 (o/some [false 2]) (o/none))) 0))))

(deftest lexicographic-comparison
  (is (neg? (s/compare-with compare [1 2] [1 3])))
  (is (pos? (s/compare-with compare [1 2 3] [1 2])))
  (is (neg? (s/compare-with compare [1] [1 2])))
  (is (zero? (s/compare-with compare [nil false] [nil false])))
  (is (zero? (s/compare-with compare [] []))))

(deftest optional-numeric-aggregates
  (is (= (o/some {:k 1 :v :first}) (s/try-min-by :k [{:k 3} {:k 1 :v :first} {:k 1 :v :last}])))
  (is (= (o/some {:k 3 :v :first}) (s/try-max-by :k [{:k 3 :v :first} {:k 1} {:k 3 :v :last}])))
  (is (= (o/some "a") (s/try-min-by identity ["c" "a" "b"])))
  (is (= (o/none) (s/try-min-by identity [])))
  (is (= (o/none) (s/try-max-by identity [])))
  (is (= (o/some 4.0) (s/try-average [2 4 6])))
  (is (= (o/some 3.0) (s/try-average-by :n [{:n 2} {:n 4}])))
  (is (= (o/none) (s/try-average []))))
