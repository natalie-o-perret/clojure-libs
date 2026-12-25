(ns clojure-libs.protocols.irc.mode
  (:require [clojure.string :as str]))

(def always-argument #{\o \O \h \v \b \e \I \q \a \k})

(defn parse [modes args]
  (loop [chars (seq modes) args (seq args) add? true result []]
    (if-let [ch (first chars)]
      (case ch
        \+ (recur (next chars) args true result)
        \- (recur (next chars) args false result)
        (let [consume? (or (always-argument ch) (and (= ch \l) add?))]
          (recur (next chars) (if consume? (next args) args) add?
                 (conj result (cond-> {:add? add? :mode ch}
                                (and consume? (seq args)) (assoc :arg (first args)))))))
      result)))

(defn format-changes [changes]
  (reduce (fn [[modes args] {:keys [mode add? arg]}]
            [(str modes (when (or (empty? modes)
                                  (not= add? (= \+ (last (filter #{\+ \-} modes)))))
                          (if add? "+" "-")) mode)
             (cond-> args (seq arg) (conj arg))])
          ["" []] changes))

(def empty-set {:flags #{} :args {} :lists {}})

(def channel-flags (set "imnsptrzcCSGNufjQKLPOART"))
(def channel-types
  (merge (zipmap channel-flags (repeat :flag))
         (zipmap [\k \l] (repeat :argument)) (zipmap [\b \e \I] (repeat :list))))

(defn apply-change
  "Pure mode state update. Classification is explicit and unknown modes are rejected."
  [state {:keys [mode add? arg]} types]
  (case (get types mode)
    :flag (update state :flags (if add? conj disj) mode)
    :argument (if add?
                (if (seq arg) (assoc-in state [:args mode] arg)
                    (throw (ex-info "Missing mode argument" {:mode mode})))
                (update state :args dissoc mode))
    :list (if (seq arg)
            (update-in state [:lists mode] (fnil (if add? conj disj) #{}) arg)
            (throw (ex-info "Missing list argument" {:mode mode})))
    (throw (ex-info "Unknown mode" {:mode mode}))))

(defn format-set [{:keys [flags args]}]
  (str "+" (apply str (sort flags)) (apply str (sort (keys args)))
       (when (seq args) (str " " (str/join " " (map args (sort (keys args))))))))
