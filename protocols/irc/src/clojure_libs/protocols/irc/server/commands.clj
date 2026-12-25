(ns clojure-libs.protocols.irc.server.commands
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.mode :as mode]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server.state :as state])
  (:import [java.time Duration]))

(defn motd [server id]
  (if (empty? (:motd server)) (state/reply server id "422" "MOTD file is missing")
      (reduce state/combine (state/reply server id "375" "Message of the day")
              (concat (map #(state/reply server id "372" %) (str/split-lines (:motd server)))
                      [(state/reply server id "376" "End of MOTD")]))))

(defn lusers [server id]
  (let [n (count (state/registered-ids server))]
    (reduce state/combine [(state/reply server id "251" (str "There are " n " users on 1 server"))
                           (state/reply server id "254" (str (count (:channels server))) "channels formed")
                           (state/reply server id "255" (str "I have " n " clients and 0 servers"))])))

(defn- list-numeric [server id code values separator]
  (reduce state/combine (state/result server [])
          (map #(state/reply server id code %) (state/chunks values separator 350))))

(defn monitor [server id msg]
  (let [subcommand (message/upper-case (message/param msg 0))
        nicks (str/split (message/param msg 1) #",")
        status (fn [s names]
                 (let [ids (map #(state/registered-nick-id s %) names)
                       online (map #(message/format-prefix (state/prefix s %)) (remove nil? ids))
                       offline (map first (filter #(nil? (second %)) (map vector names ids)))]
                   (state/combine (list-numeric s id "730" online ",") (list-numeric s id "731" offline ","))))]
    (cond
      (or (empty? subcommand) (and (#{"+" "-"} subcommand) (empty? (message/param msg 1))))
      (state/reply server id "461" "MONITOR" "Need a subcommand and nickname list")
      (= subcommand "+")
      (let [[server accepted rejected]
            (reduce (fn [[s accepted rejected] nick]
                      (let [key (message/casefold nick) current (get-in s [:clients id :monitor])]
                        (cond
                          (not (message/valid-nick? nick)) [s accepted rejected]
                          (and (not (contains? current key)) (>= (count current) 100)) [s accepted (conj rejected nick)]
                          :else [(assoc-in s [:clients id :monitor key] nick) (conj accepted nick) rejected]))) [server [] []] nicks)
            result (status server accepted)]
        (if (seq rejected) (state/combine result (state/reply server id "734" "100" (str/join "," rejected) "Monitor list is full")) result))
      (= subcommand "-") (state/result (update-in server [:clients id :monitor] #(apply dissoc % (map message/casefold nicks))) [])
      (= subcommand "C") (state/result (assoc-in server [:clients id :monitor] {}) [])
      (= subcommand "L") (state/combine (list-numeric server id "732" (sort-by message/casefold (vals (get-in server [:clients id :monitor]))) ",")
                                        (state/reply server id "733" "End of MONITOR list"))
      (= subcommand "S") (status server (vals (get-in server [:clients id :monitor])))
      :else (state/reply server id "461" "MONITOR" "Invalid MONITOR subcommand"))))

(defn away [server id msg]
  (let [text (message/param msg 0)
        server (if (seq text) (assoc-in server [:clients id :away] text) (update-in server [:clients id] dissoc :away))
        notified (state/to-many server (state/notification-peers server id "away-notify" false)
                                (state/user-message server id "AWAY" (if (seq text) [text] [])))]
    (state/combine (state/reply server id (if (seq text) "306" "305") (if (seq text) "You are away" "You are no longer away")) notified)))

(defn setname [server id msg]
  (if (empty? (:params msg)) (state/reply server id "461" "SETNAME" "Need a real name")
      (let [server (assoc-in server [:clients id :realname] (message/param msg 0))]
        (state/to-many server (state/notification-peers server id "setname" true)
                       (state/user-message server id "SETNAME" [(message/param msg 0)])))))

(def user-mode-types (zipmap "iowrxzWgB" (repeat :flag)))

(defn user-mode [server id msg]
  (let [target-name (message/param msg 0) target (state/registered-nick-id server target-name)
        text (message/param msg 1) changes (mode/parse text [])]
    (cond
      (and (not= target id) (not (state/oper? server id))) (state/reply server id "502" "Cannot change modes for other users")
      (nil? target) (state/reply server id "401" target-name "No such nick")
      (empty? text) (state/reply server id "221" (str "+" (apply str (sort (get-in server [:clients target :user-modes])))))
      (some #(not (contains? user-mode-types (:mode %))) changes) (state/reply server id "501" "Unknown user mode")
      (some #(#{\r \z} (:mode %)) changes) (state/reply server id "501" "Account and TLS modes are server-managed")
      (some #(and (= \o (:mode %)) (:add? %)) changes) (state/reply server id "481" "Use OPER to gain operator status")
      :else
      (let [[server applied] (reduce (fn [[s applied] {:keys [mode add?] :as change}]
                                       (let [current (get-in s [:clients target :user-modes]) next ((if add? conj disj) current mode)]
                                         [(cond-> (assoc-in s [:clients target :user-modes] next)
                                            (= mode \o) (assoc-in [:clients target :oper?] false))
                                          (cond-> applied (not= current next) (conj change))])) [server []] changes)]
        (if (empty? applied) (state/result server [])
            (state/to-many server [target] (state/user-message server id "MODE" [target-name (first (mode/format-changes applied))])))))))

(defn oper [server id msg]
  (let [name (message/lower-case (message/param msg 0)) password (message/param msg 1)
        hash (get-in server [:opers name :password-hash])]
    (cond
      (< (count (:params msg)) 2) (state/reply server id "461" "OPER" "Need an operator name and password")
      (not (or (get-in server [:clients id :tls?]) (:allow-insecure-auth? server)))
      (state/reply server id "464" "OPER requires secure transport")
      (not (and (sasl/password-matches? password (or hash (:dummy-oper-hash server))) hash))
      (state/reply server id "464" "Password incorrect")
      :else
      (let [server (-> server (assoc-in [:clients id :oper?] true) (update-in [:clients id :user-modes] conj \o))]
        (state/combine (state/reply server id "381" "You are now an IRC operator")
                       (state/to-many server [id] (state/server-message server "MODE" [(get-in server [:clients id :nick]) "+o"])))))))

(defn kill [server id msg]
  (let [target (state/registered-nick-id server (message/param msg 0))]
    (cond
      (not (state/oper? server id)) (state/reply server id "481" "IRC operator privileges required")
      (< (count (:params msg)) 2) (state/reply server id "461" "KILL" "Need a nickname and reason")
      (nil? target) (state/reply server id "401" (message/param msg 0) "No such nick")
      :else (let [reason (str "Killed by " (get-in server [:clients id :nick]) " (" (message/param msg 1) ")")]
              (state/combine (state/to-many server [target] (state/user-message server id "ERROR" [reason]))
                             (state/disconnect server target reason))))))

(defn wallops [server id msg]
  (cond
    (not (state/oper? server id)) (state/reply server id "481" "IRC operator privileges required")
    (empty? (:params msg)) (state/reply server id "461" "WALLOPS" "Need text")
    :else (state/to-many server (filter #(or (state/oper? server %) (contains? (get-in server [:clients % :user-modes]) \w))
                                        (state/registered-ids server))
                         (state/user-message server id "WALLOPS" [(message/param msg 0)]))))

(defn who [server id msg]
  (let [mask (if (or (empty? (message/param msg 0)) (= "0" (message/param msg 0))) "*" (message/param msg 0))
        channel (get-in server [:channels (message/casefold mask)])
        channel? (or (str/starts-with? mask "#") (str/starts-with? mask "&"))
        ids (if channel? (if (and channel (state/visible-channel? server id channel)) (:members channel) [])
                (filter (fn [target]
                          (let [client (get-in server [:clients target])]
                            (and (or (state/mask-matches? mask (:nick client))
                                     (state/mask-matches? mask (message/format-prefix (state/prefix server target))))
                                 (or (= id target) (state/oper? server id)
                                     (not (contains? (:user-modes client) \i))
                                     (contains? (state/common-peers server id) target)
                                     (= (message/casefold mask) (message/casefold (:nick client))))))) (state/registered-ids server)))
        ids (if (= "o" (message/param msg 1)) (filter #(state/oper? server %) ids) ids)
        replies (for [target (sort-by #(get-in server [:clients % :nick]) ids)
                      :let [client (get-in server [:clients target])
                            flags (str (if (:away client) "G" "H") (when (:oper? client) "*") (when channel (state/role-prefix channel target)))]]
                  (state/reply server id "352" (if channel? (:name channel) "*") (:user client) (:host client) (:name server)
                               (:nick client) flags (str "0 " (:realname client))))]
    (reduce state/combine (concat replies [(state/reply server id "315" mask "End of WHO")]))))

(defn- whois-one [server id nick]
  (if-let [target (state/registered-nick-id server nick)]
    (let [client (get-in server [:clients target])
          channels (for [key (sort (:channels client)) :let [ch (get-in server [:channels key])]
                         :when (state/visible-channel? server id ch)] (str (state/role-prefix ch target) (:name ch)))
          replies (concat [(state/reply server id "311" (:nick client) (:user client) (:host client) "*" (:realname client))]
                          (when (:account client) [(state/reply server id "330" (:nick client) (:account client) "is logged in as")])
                          [(state/reply server id "312" (:nick client) (:name server) (:network server))]
                          (map #(state/reply server id "319" (:nick client) %) (state/chunks channels " " 350))
                          (when (:oper? client) [(state/reply server id "313" (:nick client) "is an IRC operator")])
                          (when (:away client) [(state/reply server id "301" (:nick client) (:away client))])
                          [(state/reply server id "317" (:nick client)
                                        (str (max 0 (.getSeconds (Duration/between (:last-active client) (:now server)))))
                                        (str (.getEpochSecond ^java.time.Instant (:signed-on client))) "seconds idle, signon time")
                           (state/reply server id "318" nick "End of WHOIS")])]
      (reduce state/combine replies))
    (state/combine (state/reply server id "401" nick "No such nick") (state/reply server id "318" nick "End of WHOIS"))))

(defn whois [server id msg]
  (if (empty? (:params msg)) (state/reply server id "431" "No nickname given")
      (reduce state/combine (map #(whois-one server id %) (distinct (str/split (message/trailing msg) #","))))))

(defn whowas [server id msg]
  (let [nick (message/param msg 0) count-text (message/param msg 1)]
    (cond
      (empty? nick) (state/reply server id "431" "No nickname given")
      (and (seq count-text) (not (re-matches #"[1-9][0-9]{0,5}" count-text))) (state/reply server id "461" "WHOWAS" "Invalid count")
      :else
      (let [entries (take (if (seq count-text) (min 256 (Long/parseLong count-text)) 256)
                          (filter #(= (message/casefold nick) (message/casefold (:nick %))) (reverse (:whowas server))))
            replies (if (seq entries)
                      (mapcat #(vector (state/reply server id "314" (:nick %) (:user %) (:host %) "*" (:realname %))
                                       (state/reply server id "312" (:nick %) (:name server) (str (:quit-at %)))) entries)
                      [(state/reply server id "406" nick "There was no such nickname")])]
        (reduce state/combine (concat replies [(state/reply server id "369" nick "End of WHOWAS")]))))))

(defn userhost [server id msg]
  (let [values (for [nick (:params msg) :let [target (state/registered-nick-id server nick)] :when target
                     :let [client (get-in server [:clients target])]]
                 (str (:nick client) (when (:oper? client) "*") "=" (if (:away client) "-" "+") (:user client) "@" (:host client)))]
    (if (seq values) (list-numeric server id "302" values " ") (state/reply server id "302" ""))))

(defn handle [server id msg]
  (case (:command msg)
    "MOTD" (motd server id)
    "LUSERS" (lusers server id)
    "VERSION" (state/reply server id "351" "clojure-libs-irc" (:name server) "Clojure IRC server")
    "TIME" (state/reply server id "391" (:name server) (str (:now server)))
    "ADMIN" (reduce state/combine [(state/reply server id "256" (:name server) "Administrative info")
                                   (state/reply server id "257" "clojure-libs IRC server")
                                   (state/reply server id "258" "Running Clojure")
                                   (state/reply server id "259" (str "admin@" (:name server)))])
    "INFO" (reduce state/combine [(state/reply server id "371" "clojure-libs - a Clojure IRC server")
                                  (state/reply server id "371" "https://github.com/natalie-o-perret/go-libs/tree/main/protocols/irc")
                                  (state/reply server id "374" "End of INFO")])
    "STATS" (let [query (if (seq (:params msg)) (message/param msg 0) "?")
                  end (state/reply server id "219" query "End of STATS report")]
              (if (= "u" (message/lower-case query))
                (state/combine (state/reply server id "242" (str "Server Up " (max 0 (.getSeconds (Duration/between (:started-at server) (:now server)))) " seconds")) end) end))
    "WHO" (who server id msg)
    "WHOIS" (whois server id msg)
    "WHOWAS" (whowas server id msg)
    "USERHOST" (userhost server id msg)
    "ISON" (state/reply server id "303" (str/join " " (filter #(state/registered-nick-id server %) (:params msg))))
    "MONITOR" (monitor server id msg)
    "AWAY" (away server id msg)
    "SETNAME" (setname server id msg)
    "OPER" (oper server id msg)
    "KILL" (kill server id msg)
    "WALLOPS" (wallops server id msg)
    (state/reply server id "421" (:command msg) "Unknown command")))
