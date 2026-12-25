(ns clojure-libs.protocols.irc.server.history
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.history :as history]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server.state :as state])
  (:import [java.time Instant]))

(defn- fail [server id code subcommand text]
  (state/to-many server [id] (state/server-message server "FAIL" ["CHATHISTORY" code subcommand text])))

(defn- limit! [text]
  (when-not (and text (re-matches #"[1-9][0-9]{0,2}" text)) (throw (ex-info "Invalid limit" {})))
  (let [n (Long/parseLong text)]
    (when (> n 100) (throw (ex-info "Invalid limit" {}))) n))

(defn- timestamp! [selector]
  (when-not (str/starts-with? selector "timestamp=") (throw (ex-info "Invalid timestamp selector" {})))
  (Instant/parse (subs selector 10)))

(defn- batch [server id type target entries complete?]
  (let [batch? (state/cap? server id "batch") name (str "history-" (:instance-id server) "-" (:sequence server))
        start (cond-> (state/server-message server "BATCH" (cond-> [(str "+" name) type] target (conj target)))
                complete? (assoc :tags {"draft/chathistory-end" ""}))
        messages (concat (when batch? [start])
                         (map #(cond-> (:message %) batch? (assoc-in [:tags "batch"] name)) entries)
                         (when batch? [(state/server-message server "BATCH" [(str "-" name)])]))]
    (state/result (update server :sequence inc) (mapv #(vector id %) messages))))

(defn- targets [server id msg]
  (try
    (when-not (= 4 (count (:params msg))) (throw (ex-info "Invalid parameters" {})))
    (let [a (timestamp! (message/param msg 1)) b (timestamp! (message/param msg 2))
          [a b] (if (.isAfter a b) [b a] [a b]) limit (limit! (message/param msg 3))
          channel-histories (for [key (get-in server [:clients id :channels])
                                  :let [channel (get-in server [:channels key])]] [(:name channel) (:history channel)])
          all (concat channel-histories (get-in server [:clients id :private-history]))
          matches (sort-by :time #(compare %2 %1)
                           (for [[target entries] all :let [latest (peek entries) at (:time latest)]
                                 :when (and at (.isAfter ^Instant at a) (.isBefore ^Instant at b))]
                             {:time at :message (state/server-message server "CHATHISTORY" ["TARGETS" target (state/server-time at)])}))]
      (batch server id "draft/chathistory-targets" nil (take limit matches) (<= (count matches) limit)))
    (catch Exception _ (fail server id "INVALID_PARAMS" "TARGETS" "Invalid TARGETS timestamps or limit"))))

(defn handle [server id msg]
  (let [subcommand (message/upper-case (message/param msg 0)) target (message/param msg 1)
        channel? (or (str/starts-with? target "#") (str/starts-with? target "&"))
        channel (get-in server [:channels (message/casefold target)])]
    (cond
      (not (state/cap? server id "draft/chathistory")) (state/reply server id "421" "CHATHISTORY" "Capability not enabled")
      (= subcommand "TARGETS") (targets server id msg)
      (not= (count (:params msg)) (if (= subcommand "BETWEEN") 5 4))
      (fail server id "INVALID_PARAMS" subcommand "Invalid parameters")
      (and channel? (not (contains? (:members channel) id)))
      (fail server id "INVALID_TARGET" subcommand "Messages could not be retrieved")
      :else
      (try
        (let [limit (limit! (message/trailing msg))
              entries (if channel? (:history channel) (get-in server [:clients id :private-history (message/casefold target)] []))
              selection (history/select-history entries subcommand (subvec (:params msg) 2 (dec (count (:params msg)))) limit)]
          (batch server id "chathistory" (if channel? (:name channel) target) (:entries selection) (:complete? selection)))
        (catch Exception e
          (fail server id (if (str/includes? (.getMessage e) "selector") "INVALID_MSGREFTYPE" "INVALID_PARAMS")
                subcommand "Invalid history reference or limit"))))))
