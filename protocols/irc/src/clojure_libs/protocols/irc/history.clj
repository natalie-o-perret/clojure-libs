(ns clojure-libs.protocols.irc.history
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message])
  (:import [java.time Instant]))

(defrecord Ring [capacity state])

(defn ring [capacity]
  (when-not (and (integer? capacity) (pos? capacity) (<= capacity 1000000))
    (throw (ex-info "Invalid ring capacity" {:capacity capacity})))
  (->Ring capacity (atom {:items (vec (repeat capacity nil)) :next 0 :size 0})))

(defn push! [{:keys [capacity state]} value]
  (swap! state (fn [{:keys [items next size]}]
                 {:items (assoc items next value)
                  :next (mod (inc next) capacity) :size (min capacity (inc size))}))
  value)

(defn snapshot [{:keys [capacity state]}]
  (let [{:keys [items next size]} @state start (mod (- next size) capacity)]
    (mapv #(nth items (mod (+ start %) capacity)) (range size))))

(defn clear! [{:keys [capacity state]}]
  (reset! state {:items (vec (repeat capacity nil)) :next 0 :size 0}))

(defn- reference [entries selector]
  (cond
    (str/starts-with? selector "timestamp=")
    (try {:time (Instant/parse (subs selector 10))}
         (catch Exception _ (throw (ex-info "Invalid history timestamp" {}))))
    (str/starts-with? selector "msgid=")
    (let [id (subs selector 6)]
      (when (empty? id) (throw (ex-info "Empty message ID" {})))
      (first (keep-indexed (fn [i entry]
                             (when (= id (get-in entry [:message :tags "msgid"])) {:index i})) entries)))
    :else (throw (ex-info "Unsupported history selector" {}))))

(defn select-history
  "Entries are ascending {:time Instant :message map}. Returns :entries and :complete?."
  [entries subcommand selectors limit]
  (let [entries (vec entries) subcommand (message/upper-case subcommand)]
    (when-not (and (integer? limit) (pos? limit) (<= limit 1000)
                   (#{"LATEST" "BEFORE" "AFTER" "AROUND" "BETWEEN"} subcommand)
                   (= (count selectors) (if (= subcommand "BETWEEN") 2 1)))
      (throw (ex-info "Invalid history request" {})))
    (let [latest? (= subcommand "LATEST") wildcard? (and latest? (= selectors ["*"]))
          first-ref (when-not wildcard? (reference entries (first selectors)))
          second-ref (when (= subcommand "BETWEEN") (reference entries (second selectors)))
          before? (fn [i e ref]
                    (if (contains? ref :index) (< i (:index ref))
                        (.isBefore ^Instant (:time e) ^Instant (:time ref))))
          after? (fn [i e ref]
                   (if (contains? ref :index) (> i (:index ref))
                       (.isAfter ^Instant (:time e) ^Instant (:time ref))))
          matching (fn [pred ref] (vec (keep-indexed #(when (pred %1 %2 ref) %2) entries)))
          tail #(vec (take-last limit %)) head #(vec (take limit %))]
      (if (and (not wildcard?) (or (nil? first-ref) (and (= subcommand "BETWEEN") (nil? second-ref))))
        {:entries [] :complete? true}
        (if (= subcommand "AROUND")
          (let [left (matching before? first-ref) right (matching after? first-ref)
                n-left (min (count left) (quot limit 2)) n-right (min (count right) (- limit n-left))
                n-left (min (count left) (- limit n-right))]
            {:entries (into (vec (take-last n-left left)) (take n-right right))
             :complete? (<= (+ (count left) (count right)) limit)})
          (let [forward? (when second-ref
                           (if (and (contains? first-ref :index) (contains? second-ref :index))
                             (< (:index first-ref) (:index second-ref))
                             (let [time-of #(or (:time %) (:time (nth entries (:index %))))]
                               (.isBefore ^Instant (time-of first-ref) ^Instant (time-of second-ref)))))
                matches (case subcommand
                          "LATEST" (if wildcard? entries (matching after? first-ref))
                          "BEFORE" (matching before? first-ref)
                          "AFTER" (matching after? first-ref)
                          "BETWEEN" (vec (keep-indexed
                                          (fn [i e]
                                            (when (if forward?
                                                    (and (after? i e first-ref) (before? i e second-ref))
                                                    (and (before? i e first-ref) (after? i e second-ref))) e)) entries)))]
            {:entries ((if (or latest? (= subcommand "BEFORE") (and (= subcommand "BETWEEN") (not forward?))) tail head) matches)
             :complete? (<= (count matches) limit)}))))))

(defn store
  "Bounded globally as well as per target. Keys include account, network and target."
  ([capacity] (store capacity 1024))
  ([capacity max-targets]
   (when-not (and (integer? capacity) (<= 1 capacity 1000000)
                  (integer? max-targets) (<= 1 max-targets 100000))
     (throw (ex-info "Invalid history store limits" {})))
   {:capacity capacity :max-targets max-targets :buffers (atom {})}))

(defn append! [{:keys [buffers capacity max-targets]} account network target time message]
  (let [key [account network target]
        buffers (swap! buffers (fn [m]
                                 (if (contains? m key) m
                                     (if (< (count m) max-targets) (assoc m key (ring capacity))
                                         (throw (ex-info "History target limit reached" {}))))))]
    (push! (get buffers key) {:time time :message message})))

(defn query [store account network target subcommand selectors limit]
  (select-history (if-let [buffer (get @(:buffers store) [account network target])]
                    (snapshot buffer) []) subcommand selectors limit))
