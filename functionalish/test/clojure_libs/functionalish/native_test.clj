(ns clojure-libs.functionalish.native-test
  "Executable examples of the native collection and pipeline migration."
  (:require [clojure.test :refer [deftest is]]
            [clojure.set :as sets]
            [clojure.string :as str]
            [clojure-libs.functionalish.option :as o]
            [clojure-libs.functionalish.seq :as s]))

(deftest sequence-slice-and-list-migration
  (doseq [items [(range 1 7) [1 2 3 4 5 6] '(1 2 3 4 5 6)]]
    (is (= ["2" "4" "6"] (->> items (filter even?) (map str) vec)))
    (is (= 21 (reduce + 0 items)))
    (is (= [0 1 3 6 10 15 21] (reductions + 0 items)))
    (is (= [1 2] (take 2 items)))
    (is (= [3 4 5 6] (drop 2 items)))
    (is (= [1 3 5] (remove even? items)))
    (is (= [6 5 4 3 2 1] (reverse items)))
    (is (= [1 2 3 4 5 6 7] (concat items [7]))))
  (is (= [0 2 4 6 8] (map #(* 2 %) (range 5))))
  (is (= [0 1 4 9] (take 4 (map #(* % %) (range)))))
  (is (= [false false false] (repeat 3 false)))
  (is (= [[1 :a] [2 :b]] (map vector [1 2 3] [:a :b]))))

(deftest sequence-compositions
  (is (= [[1 2] [2 3] [3 4]] (partition 2 1 [1 2 3 4])))
  (is (= [[1 2] [3 4] [5]] (partition-all 2 [1 2 3 4 5])))
  (is (= [1 :sep 2 :sep 3] (interpose :sep [1 2 3])))
  (is (= [0 2 4] (take-nth 2 (range 6))))
  (is (= [1 2 1 2 1] (take 5 (cycle [1 2]))))
  (is (= [1 nil false] (distinct [1 nil 1 false nil false])))
  (is (= {1 3 2 2 3 1} (frequencies [1 2 1 3 2 1])))
  (let [excluded #{nil false}]
    (is (= [1 1 2] (remove #(contains? excluded %) [nil 1 false 1 2]))))
  (is (= [[1 :a] [1 :b] [2 :a] [2 :b]] (for [x [1 2] y [:a :b]] [x y])))
  (is (= [nil false] (s/choose identity [(o/some nil) (o/none) (o/some false)]))))

(deftest native-set-migration
  (let [original #{1 2}
        added (conj original 3)]
    (is (= #{1 2} original))
    (is (= #{1 2 3} added))
    (is (= #{2 3} (disj added 1))))
  (is (= #{1 2 3} (sets/union #{1 2} #{2 3})))
  (is (= #{2} (sets/intersection #{1 2} #{2 3})))
  (is (= #{1} (sets/difference #{1 2} #{2 3})))
  (is (= #{1 3} (sets/union (sets/difference #{1 2} #{2 3})
                            (sets/difference #{2 3} #{1 2}))))
  (is (sets/subset? #{1} #{1 2}))
  (is (sets/superset? #{1 2} #{1}))
  (is (contains? #{nil false} nil))
  (is (contains? #{nil false} false))
  (is (= #{0 1} (into #{} (map #(mod % 2)) #{1 2 3 4})))
  (is (= #{nil false} (set (s/choose identity [(o/some nil) (o/some false) (o/none)])))))

(deftest native-kv-migration
  (let [m {:a 1 :b 2 :c 3}]
    (is (= m (into {} (seq m))))
    (is (= #{:a :b :c} (set (keys m))))
    (is (= #{1 2 3} (set (vals m))))
    (is (= {:a 2 :b 4 :c 6} (update-vals m #(* 2 %))))
    (is (= {"a" 1 "b" 2 "c" 3} (update-keys m name)))
    (is (= {:b 2 :c 3} (into {} (filter (fn [[_ value]] (> value 1))) m)))
    (is (= 6 (reduce-kv (fn [acc _ value] (+ acc value)) 0 m))))
  (is (= {:a 2} (into {} [[:a 1] [:a 2]])))
  (is (contains? {:a nil :b false} :a))
  (is (contains? {:a nil :b false} :b))
  (is (= {"aa" "1!" "bb" "2!"}
         (into {} (map (fn [[k value]] [(str k k) (str value "!")])) {"a" 1 "b" 2}))))

(deftest native-tuples-and-pipes
  (let [tuple [nil false 3]]
    (is (= [nil false 3 4] (conj tuple 4)))
    (is (= [false nil] (vec (reverse (subvec tuple 0 2)))))
    (is (= [:present false 3] (update tuple 0 (constantly :present))))
    (is (= [nil 3] (vec (s/remove-at 1 tuple)))))
  (is (= 6 (apply + [1 2 3])))
  (is (= [2 4] (mapv #(* 2 %) [1 2])))
  (is (= "hello" (-> "  HELLO  " str/trim str/lower-case)))
  (is (= 8 ((comp #(* 2 %) inc) 3)))
  (is (= 8 (reduce (fn [value f] (f value)) 3 [inc #(* 2 %)])))
  (is (= 7 ((partial + 3) 4)))
  (is (= 2 (((fn [a] (fn [b] (- a b))) 5) 3)))
  (is ((every-pred pos? even?) 4))
  (is ((some-fn neg? odd?) 3))
  (let [seen (atom [])
        tap (fn [value] (swap! seen conj value) value)]
    (is (= 4 (-> 3 inc tap)))
    (is (= [4] @seen))))
