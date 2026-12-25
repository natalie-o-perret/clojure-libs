(ns clojure-libs.functionalish.result
  "First-error results. Functions take the result first."
  (:refer-clojure :exclude [map contains? flatten sequence])
  (:require [clojure-libs.functionalish.option :as option]))

(defrecord Result [ok? value error])

(defn ok [value] (->Result true value nil))
(defn err [error] (->Result false nil error))
(defn ok? [r] (true? (:ok? r)))
(defn err? [r] (false? (:ok? r)))

(defn try-call
  "Call f and wrap ordinary exceptions with their original cause. Interrupts propagate."
  [f & args]
  (try
    (ok (apply f args))
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (throw e))
    (catch Exception e
      (err (ex-info (str "result.Try: " (.getMessage e)) {} e)))))

(defn unwrap [r]
  (if (ok? r) (:value r)
      (throw (ex-info "result: unwrap called on Err" {:error (:error r)}))))

(defn unwrap-err [r]
  (if (err? r) (:error r)
      (throw (ex-info "result: unwrap-err called on Ok" {:result r}))))

(defn unwrap-or [r default] (if (ok? r) (:value r) default))
(defn unwrap-or-else [r f] (if (ok? r) (:value r) (f (:error r))))
(defn map [r f] (if (ok? r) (ok (f (:value r))) r))
(defn map-err [r f] (if (err? r) (err (f (:error r))) r))
(defn bind [r f] (if (ok? r) (f (:value r)) r))
(defn or-else [r f] (if (ok? r) r (f (:error r))))

(defn tee [r f]
  (when (ok? r) (f (:value r)))
  r)

(defn tee-err [r f]
  (when (err? r) (f (:error r)))
  r)

(defn to-option [r] (if (ok? r) (option/some (:value r)) (option/none)))

(defn from-option [o error]
  (if (option/some? o) (ok (option/unwrap o)) (err error)))

(defn zip-with [a b f]
  (cond (err? a) a
        (err? b) b
        :else (ok (f (:value a) (:value b)))))

(defn zip [a b] (zip-with a b vector))
(defn flatten [r] (bind r identity))
(defn contains? [r value] (and (ok? r) (= (:value r) value)))

(defn traverse
  "Apply f in source order, stopping before the element after the first Err."
  [f items]
  (reduce (fn [acc item]
            (let [r (f item)]
              (if (err? r) (reduced r)
                  (ok (conj (:value acc) (:value r))))))
          (ok []) items))

(defn sequence [results] (traverse identity results))
