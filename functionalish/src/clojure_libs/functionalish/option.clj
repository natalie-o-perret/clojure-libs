(ns clojure-libs.functionalish.option
  "Explicit presence, including present nil and false. Functions take the option first."
  (:refer-clojure :exclude [some some? map filter contains? flatten]))

(defrecord Option [present? value])

(defn some [value] (->Option true value))
(defn none [] (->Option false nil))
(defn some? [o] (true? (:present? o)))
(defn none? [o] (false? (:present? o)))

(defn unwrap [o]
  (if (some? o) (:value o)
      (throw (ex-info "option: unwrap called on None" {:option o}))))

(defn unwrap-or [o default] (if (some? o) (:value o) default))
(defn unwrap-or-else [o f] (if (some? o) (:value o) (f)))
(defn filter [o pred] (if (and (some? o) (pred (:value o))) o (none)))
(defn to-vector [o] (if (some? o) [(:value o)] []))
(defn map [o f] (if (some? o) (some (f (:value o))) o))
(defn bind [o f] (if (some? o) (f (:value o)) o))
(defn or-else [o f] (if (some? o) o (f)))

(defn tee [o f]
  (when (some? o) (f (:value o)))
  o)

(defn tee-none [o f]
  (when (none? o) (f))
  o)

(defn zip-with [a b f]
  (if (and (some? a) (some? b))
    (some (f (:value a) (:value b)))
    (none)))

(defn zip [a b] (zip-with a b vector))
(defn flatten [o] (bind o identity))
(defn contains? [o value] (and (some? o) (= (:value o) value)))
