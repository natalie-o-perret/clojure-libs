(ns clojure-libs.protocols.irc.server.capabilities
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.server.state :as state]))

(def supported
  #{"server-time" "message-tags" "batch" "draft/chathistory" "echo-message" "multi-prefix"
    "away-notify" "extended-join" "setname" "cap-notify" "invite-notify" "userhost-in-names"
    "no-implicit-names" "standard-replies" "account-tag" "account-notify" "chghost"
    "extended-monitor" "labeled-response"})

(defn advertised [server id]
  (let [client (get-in server [:clients id]) sts (:sts server)
        sts-value (when (and sts (>= (:cap-version client) 302))
                    (if-not (:tls? client)
                      (str "port=" (:port sts))
                      (when (some #(= (message/lower-case %) (message/lower-case (or (:server-name client) ""))) (:hostnames sts))
                        (str "duration=" (:duration-seconds sts) (when (:preload? sts) ",preload")))))]
    (cond-> (zipmap supported (repeat ""))
      (and (seq (:accounts server)) (or (:tls? client) (:allow-insecure-auth? server))) (assoc "sasl" "PLAIN")
      sts-value (assoc "sts" sts-value))))

(defn- cap-reply [server id command tokens]
  (let [parts (or (seq (state/chunks tokens " " 350)) [""])
        nick (get-in server [:clients id :nick] "*")]
    (state/result server
                  (map-indexed (fn [i text]
                                 [id (state/server-message server "CAP"
                                                           (into [nick command] (if (< i (dec (count parts))) ["*" text] [text])))]) parts))))

(defn handle [server id msg]
  (let [client (get-in server [:clients id]) subcommand (message/upper-case (message/param msg 0))
        negotiating #(cond-> % (not (:registered? client)) (assoc-in [:clients id :cap?] true))]
    (case subcommand
      "LS" (let [version (if (re-matches #"[0-9]{1,6}" (message/param msg 1)) (Long/parseLong (message/param msg 1)) 0)
                 server (cond-> (negotiating server)
                          (>= version 302) (-> (assoc-in [:clients id :cap-version] version)
                                               (update-in [:clients id :caps] conj "cap-notify")))]
             (cap-reply server id "LS"
                        (sort (for [[name value] (advertised server id)]
                                (str name (when (and (>= (get-in server [:clients id :cap-version]) 302) (seq value)) (str "=" value)))))))
      "LIST" (cap-reply server id "LIST" (sort (:caps client)))
      "REQ" (let [requested (str/split (message/param msg 1) #" +") available (advertised server id)
                  valid? (and (seq requested)
                              (every? #(let [name (str/replace % #"^-" "")]
                                         (and (contains? available name) (not= "sts" name))) requested))
                  server (negotiating server)]
              (if-not valid?
                (cap-reply server id "NAK" [(message/param msg 1)])
                (let [server (reduce (fn [s token]
                                       (let [disable? (str/starts-with? token "-") name (str/replace token #"^-" "")]
                                         (if (and disable? (= name "cap-notify") (>= (:cap-version client) 302)) s
                                             (update-in s [:clients id :caps] (if disable? disj conj) name)))) server requested)]
                  (cap-reply server id "ACK" [(str/join " " requested)]))))
      "END" (let [server (-> server (assoc-in [:clients id :cap?] false) (update-in [:clients id] dissoc :sasl-buffer))]
              (if (contains? client :sasl-buffer) (state/reply server id "906" "SASL authentication aborted") (state/result server [])))
      (state/reply server id "410" subcommand "Invalid CAP subcommand"))))

(defn render [msg capabilities]
  (let [special {"time" "server-time" "account" "account-tag" "batch" "batch" "label" "labeled-response"
                 "draft/chathistory-end" "draft/chathistory"}
        tags (into {} (filter (fn [[key _]] (contains? capabilities (get special key "message-tags"))) (:tags msg)))]
    (cond-> (dissoc msg :tags) (seq tags) (assoc :tags tags))))

(defn- prepare-message [before after id msg]
  (let [caps (or (get-in after [:clients id :caps]) (get-in before [:clients id :caps]) #{})
        msg (cond-> msg
              (and (caps "server-time") (not (contains? (:tags msg) "time"))) (assoc-in [:tags "time"] (state/server-time (:now after))))]
    (render msg caps)))

(defn finish-result
  "Prepare per-recipient messages and scope labels to the requesting connection."
  [before id request result]
  (let [after (:state result) label (get-in request [:tags "label"])
        labeled? (and (string? label) (<= 1 (message/utf8-size label) 64) (not= "QUIT" (:command request))
                      (state/cap? before id "labeled-response") (state/cap? before id "batch"))
        outgoing (mapv (fn [[to msg]] [to (prepare-message before after to msg)]) (:send result))
        immediate (mapv (fn [[to msg]] [to (prepare-message before after to msg)]) (:immediate result))
        replies (mapv second (filter #(= id (first %)) outgoing))
        others (filterv #(not= id (first %)) outgoing)
        batch (str "label-" (:instance-id after) "-" (:sequence after))
        decorate #(prepare-message before after id %)
        response (cond
                   (not labeled?) nil
                   (empty? replies) [(decorate (assoc (state/server-message after "ACK" []) :tags {"label" label}))]
                   (= 1 (count replies)) [(assoc-in (first replies) [:tags "label"] label)]
                   (and (= "BATCH" (:command (first replies))) (str/starts-with? (message/param (first replies) 0) "+"))
                   (assoc replies 0 (assoc-in (first replies) [:tags "label"] label))
                   :else (into [(decorate (assoc (state/server-message after "BATCH" [(str "+" batch) "labeled-response"])
                                                 :tags {"label" label}))]
                               (concat (map #(assoc-in % [:tags "batch"] batch) replies)
                                       [(decorate (state/server-message after "BATCH" [(str "-" batch)]))])))
        result (cond-> (dissoc result :immediate)
                 (and labeled? (> (count replies) 1) (not= "BATCH" (:command (first replies)))) (update :state update :sequence inc))
        sends (if labeled? (into (into others immediate) (map #(vector id %) response)) (into immediate outgoing))]
    (doseq [[_ msg] sends] (message/format msg))
    (assoc result :send sends)))

(defn join-message [server source recipient channel]
  (cond-> (state/user-message server source "JOIN" [channel])
    (state/cap? server recipient "extended-join")
    (update :params into [(get-in server [:clients source :account] "*") (get-in server [:clients source :realname])])))

(defn identity-change [before server id]
  (let [old (get-in before [:clients id]) client (get-in server [:clients id])
        account-changed? (not= (:account old) (:account client)) host-changed? (not= (:host old) (:host client))
        old-prefix (state/prefix before id)
        account-msg (assoc (state/user-message server id "ACCOUNT" [(:account client)]) :prefix old-prefix)
        account-result (if (and (:registered? old) account-changed?)
                         (state/to-many server (state/notification-peers server id "account-notify" true) account-msg)
                         (state/result server []))]
    (if-not (and (:registered? old) host-changed?) account-result
            (let [peers (state/notification-peers server id "chghost" true)
                  changed (state/to-many server peers (assoc (state/user-message server id "CHGHOST" [(:user client) (:host client)]) :prefix old-prefix))
                  legacy (remove #(state/cap? server % "chghost") (state/common-peers server id))
                  legacy-sends (mapcat
                                (fn [peer]
                                  (into [[peer (assoc (state/user-message server id "QUIT" ["Changing hostname"]) :prefix old-prefix)]]
                                        (mapcat (fn [key]
                                                  (let [channel (get-in server [:channels key])]
                                                    (when (contains? (:members channel) peer)
                                                      (into [[peer (join-message server id peer (:name channel))]]
                                                            (for [[mode field _] state/role-fields :when (contains? (get channel field) id)]
                                                              [peer (state/server-message server "MODE" [(:name channel) (str "+" mode) (:nick client)])])))))
                                                (sort (:channels client))))) legacy)]
              (state/combine (state/combine account-result changed) (state/result server legacy-sends))))))
