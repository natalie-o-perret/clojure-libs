(ns clojure-libs.protocols.irc.server.state
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message])
  (:import [java.time Instant]
           [java.time.format DateTimeFormatterBuilder]))

(def ^:private time-formatter (.toFormatter (.appendInstant (DateTimeFormatterBuilder.) 3)))
(defn server-time [instant] (.format time-formatter instant))

(def role-fields [[\q :owners \~] [\a :admins \&] [\o :ops \@] [\h :halfops \%] [\v :voices \+]])

(defn initial-state [options]
  (merge {:name "irc.local" :network "ClojureNet" :motd "Welcome to ClojureNet"
          :clients {} :channels {} :accounts {} :opers {} :sequence 0 :now Instant/EPOCH
          :started-at (:now options Instant/EPOCH) :whowas [] :clients-total 0
          :instance-id (str (java.util.UUID/randomUUID))
          :history-limit 500 :max-channels 1024 :max-channels-per-user 32}
         options))

(defn add-client [state id {:keys [tls? host server-name]}]
  (-> state
      (update :clients-total inc)
      (assoc-in [:clients id] {:caps #{} :channels #{} :tls? tls? :host (or host "localhost")
                               :server-name server-name :user-modes (if tls? #{\z} #{}) :oper? false
                               :monitor {} :private-history {} :signed-on (:now state) :last-active (:now state)
                               :registered? false :cap? false :cap-version 0 :auth-attempts 0
                               :pass-ok? (nil? (:password-hash state))})))

(defn nick-id
  "Nickname reservation lookup, including connections still registering."
  [state nick]
  (first (for [[id client] (:clients state)
               :when (= (message/casefold (or (:nick client) "")) (message/casefold nick))] id)))

(defn registered-nick-id [state nick]
  (let [id (nick-id state nick)] (when (get-in state [:clients id :registered?]) id)))
(defn registered-ids [state]
  (for [[id client] (:clients state) :when (:registered? client)] id))
(defn oper? [state id] (true? (get-in state [:clients id :oper?])))
(defn cap? [state id capability] (contains? (get-in state [:clients id :caps]) capability))
(defn prefix [state id] (select-keys (get-in state [:clients id]) [:nick :user :host]))
(defn server-message [state command params]
  {:prefix {:nick (:name state)} :command command :params (vec params)})
(defn user-message [state id command params]
  (cond-> {:prefix (prefix state id) :command command :params (vec params)}
    (get-in state [:clients id :account]) (assoc :tags {"account" (get-in state [:clients id :account])})))

(defn result [state sends] {:state state :send (vec sends) :close #{}})
(defn reply [state id numeric & params]
  (result state [[id (server-message state numeric (into [(get-in state [:clients id :nick] "*")] params))]]))
(defn combine [a b]
  (cond-> {:state (:state b) :send (into (:send a) (:send b)) :close (into (:close a) (:close b))}
    (or (:immediate a) (:immediate b)) (assoc :immediate (into (vec (:immediate a)) (:immediate b)))))
(defn to-many [state ids msg] (result state (mapv #(vector % msg) ids)))

(defn chunks [values separator maximum]
  (loop [values (seq values) current [] size 0 out []]
    (if-let [value (first values)]
      (let [next-size (+ size (if (seq current) (message/utf8-size separator) 0) (message/utf8-size value))]
        (if (and (seq current) (> next-size maximum))
          (recur values [] 0 (conj out (str/join separator current)))
          (recur (next values) (conj current value) next-size out)))
      (cond-> out (seq current) (conj (str/join separator current))))))

(defn common-peers [state id]
  (disj (reduce into #{id} (map #(get-in state [:channels % :members] #{})
                                (get-in state [:clients id :channels]))) id))
(defn role-prefix [channel id]
  (apply str (for [[_ field prefix] role-fields :when (contains? (get channel field) id)] prefix)))
(defn channel-oper? [channel id]
  (boolean (some #(contains? (get channel %) id) [:owners :admins :ops])))
(defn visible-channel? [_state id channel]
  (or (contains? (:members channel) id)
      (not (some (get-in channel [:modes :flags]) [\s \p]))))

(defn mask-matches? [mask source]
  (let [mask (message/casefold mask) source (message/casefold source) m (count mask) n (count source)]
    (loop [i 0 j 0 star -1 matched 0]
      (cond
        (= j n) (every? #{\*} (subs mask i))
        (and (< i m) (or (= \? (nth mask i)) (= (nth mask i) (nth source j)))) (recur (inc i) (inc j) star matched)
        (and (< i m) (= \* (nth mask i))) (recur (inc i) j i j)
        (and (>= star 0) (< matched n)) (recur (inc star) (inc matched) star (inc matched))
        :else false))))

(defn remove-from-channel [state id key]
  (let [state (reduce #(update-in %1 [:channels key %2] disj id)
                      (update-in state [:clients id :channels] disj key)
                      (into [:members :invited] (map second role-fields)))]
    (if (seq (get-in state [:channels key :members])) state (update state :channels dissoc key))))

(defn monitor-event [state nick online-id]
  (let [key (message/casefold nick) code (if online-id "730" "731")
        value (if online-id (message/format-prefix (prefix state online-id)) nick)]
    (result state (for [watcher (registered-ids state)
                        :when (and (not= watcher online-id) (contains? (get-in state [:clients watcher :monitor]) key))]
                    [watcher (server-message state code [(get-in state [:clients watcher :nick]) value])]))))

(defn notification-peers [state id capability include-self?]
  (let [nick (message/casefold (get-in state [:clients id :nick]))
        shared (common-peers state id)
        watched (for [watcher (registered-ids state)
                      :when (and (not= watcher id) (cap? state watcher "extended-monitor")
                                 (contains? (get-in state [:clients watcher :monitor]) nick))] watcher)]
    (set (filter #(cap? state % capability) (concat shared watched (when include-self? [id]))))))

(defn remember-user [state id]
  (let [client (get-in state [:clients id])]
    (if (:registered? client)
      (update state :whowas #(vec (take-last 256 (conj % (assoc (select-keys client [:nick :user :host :realname]) :quit-at (:now state))))))
      state)))

(defn disconnect [state id reason]
  (if-let [client (get-in state [:clients id])]
    (let [sent (if (:registered? client)
                 (to-many state (common-peers state id) (user-message state id "QUIT" [reason])) (result state []))
          state (reduce #(remove-from-channel %1 id %2) (remember-user state id) (:channels client))
          state (-> state (update :clients dissoc id)
                    (update :channels #(into {} (for [[key channel] %] [key (update channel :invited disj id)]))))
          sent (assoc sent :state state :close #{id})]
      (if (:registered? client) (combine sent (monitor-event state (:nick client) nil)) sent))
    (result state [])))

(defn append-private [state id target entry]
  (let [key (message/casefold target) histories (get-in state [:clients id :private-history])
        histories (if (and (not (contains? histories key)) (>= (count histories) 128))
                    (dissoc histories (apply min-key #(-> histories (get %) peek :time .toEpochMilli) (keys histories))) histories)]
    (assoc-in state [:clients id :private-history]
              (update histories key #(vec (take-last (:history-limit state) (conj (or % []) entry)))))))
