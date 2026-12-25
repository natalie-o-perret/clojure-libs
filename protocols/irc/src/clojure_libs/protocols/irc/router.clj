(ns clojure-libs.protocols.irc.router
  "Pure IRC server routing. Network code applies the returned sends and closes."
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.history :as history]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.mode :as mode]
            [clojure-libs.protocols.irc.sasl :as sasl])
  (:import [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.time Instant]))

(def caps #{"server-time" "message-tags" "batch" "draft/chathistory" "echo-message" "multi-prefix" "account-tag"})

(defn initial-state [options]
  (merge {:name "irc.local" :network "ClojureNet" :motd "Welcome to ClojureNet"
          :clients {} :channels {} :accounts {} :sequence 0 :now Instant/EPOCH
          :instance-id (str (java.util.UUID/randomUUID))
          :history-limit 500 :max-channels 1024 :max-channels-per-user 32}
         options))

(defn add-client [state id {:keys [tls? host]}]
  (assoc-in state [:clients id] {:caps #{} :channels #{} :tls? tls? :host (or host "localhost")
                                 :registered? false :cap? false :auth-attempts 0
                                 :pass-ok? (nil? (:password-hash state))}))

(defn nick-id
  "Find a reserved nickname, including connections still registering."
  [state nick]
  (first (for [[id client] (:clients state)
               :when (= (message/casefold (or (:nick client) "")) (message/casefold nick))] id)))

(defn- registered-nick-id [state nick]
  (let [id (nick-id state nick)]
    (when (get-in state [:clients id :registered?]) id)))

(defn prefix [state id]
  (select-keys (get-in state [:clients id]) [:nick :user :host]))

(defn server-message [state command params]
  {:prefix {:nick (:name state)} :command command :params (vec params)})

(defn render
  "Render tags per recipient. Never leak a capability to an unnegotiated peer."
  [msg capabilities]
  (let [tags (into {} (filter (fn [[key _]]
                                (or (and (= key "time") (capabilities "server-time"))
                                    (and (= key "account") (capabilities "account-tag"))
                                    (and (= key "batch") (capabilities "batch"))
                                    (and (= key "label") (capabilities "labeled-response"))
                                    (and (not (#{"time" "account" "batch" "label"} key)) (capabilities "message-tags"))))
                              (:tags msg)))]
    (cond-> (dissoc msg :tags) (seq tags) (assoc :tags tags))))

(defn- result [state sends] {:state state :send (vec sends) :close #{}})
(defn- reply [state id numeric & params]
  (result state [[id (server-message state numeric (into [(get-in state [:clients id :nick] "*")] params))]]))
(defn- combine [a b]
  {:state (:state b) :send (into (:send a) (:send b)) :close (into (:close a) (:close b))})
(defn- to-many [state ids msg]
  (result state (mapv #(vector % msg) ids)))
(defn- user-message [state id command params]
  {:prefix (prefix state id) :command command :params (vec params)})

(defn- common-peers [state id]
  (disj (reduce into #{id} (map #(get-in state [:channels % :members] #{})
                                (get-in state [:clients id :channels]))) id))

(defn- remove-from-channel [state id key]
  (let [state (-> state
                  (update-in [:clients id :channels] disj key)
                  (update-in [:channels key :members] disj id)
                  (update-in [:channels key :ops] disj id)
                  (update-in [:channels key :voices] disj id)
                  (update-in [:channels key :invited] disj id))]
    (if (seq (get-in state [:channels key :members])) state (update state :channels dissoc key))))

(defn disconnect [state id reason]
  (if-let [client (get-in state [:clients id])]
    (let [sends (if (:registered? client)
                  (mapv #(vector % (user-message state id "QUIT" [reason])) (common-peers state id)) [])
          state (reduce #(remove-from-channel %1 id %2) state (:channels client))]
      (assoc (result (-> state
                         (update :clients dissoc id)
                         (update :channels #(into {} (for [[key channel] %] [key (update channel :invited disj id)])))) sends)
             :close #{id}))
    (result state [])))

(defn- register [state id]
  (let [{:keys [nick user registered? cap? pass-ok? account]} (get-in state [:clients id])]
    (cond
      (or registered? cap? (nil? nick) (nil? user)) (result state [])
      (not pass-ok?) (assoc (reply state id "464" "Password incorrect") :close #{id})
      (and (:require-auth? state) (not account)) (assoc (reply state id "464" "Authentication required") :close #{id})
      :else (let [state (assoc-in state [:clients id :registered?] true)]
              (result state
                      [[id (server-message state "001" [nick (str "Welcome to " (:network state) " " nick)])]
                       [id (server-message state "002" [nick (str "Your host is " (:name state))])]
                       [id (server-message state "005" [nick "CASEMAPPING=rfc1459" "CHANTYPES=#&" "PREFIX=(ov)@+"
                                                        "CHANMODES=beI,k,l,imnpst" "NICKLEN=30" "CHATHISTORY=100" "are supported"])]
                       [id (server-message state "376" [nick "End of MOTD"])]])))))

(defn- advertised [state id]
  (cond-> caps
    (and (seq (:accounts state))
         (or (get-in state [:clients id :tls?]) (:allow-insecure-auth? state))) (conj "sasl=PLAIN")))

(defn- cap [state id msg]
  (let [subcommand (message/upper-case (message/param msg 0))
        client (get-in state [:clients id])
        target (or (:nick client) "*")
        cap-reply (fn [state command text]
                    (result state [[id (server-message state "CAP" [target command text])]]))]
    (case subcommand
      "LS" (cap-reply (cond-> state (not (:registered? client)) (assoc-in [:clients id :cap?] true))
                      "LS" (str/join " " (sort (advertised state id))))
      "LIST" (cap-reply state "LIST" (str/join " " (sort (:caps client))))
      "REQ" (let [requested (str/split (message/param msg 1) #" +")
                  available (set (map #(first (str/split % #"=" 2)) (advertised state id)))
                  valid? (and (seq requested) (every? #(available (str/replace % #"^-" "")) requested))]
              (if valid?
                (cap-reply (reduce (fn [s token]
                                     (update-in s [:clients id :caps]
                                                (if (str/starts-with? token "-") disj conj)
                                                (str/replace token #"^-" ""))) state requested)
                           "ACK" (str/join " " requested))
                (cap-reply state "NAK" (str/join " " requested))))
      "END" (result (assoc-in state [:clients id :cap?] false) [])
      (reply state id "410" subcommand "Invalid CAP subcommand"))))

(defn- auth-failure [state id]
  (let [state (-> state (update-in [:clients id :auth-attempts] inc)
                  (update-in [:clients id] dissoc :sasl-buffer))]
    (cond-> (reply state id "904" "SASL authentication failed")
      (>= (get-in state [:clients id :auth-attempts]) 3) (assoc :close #{id}))))

(defn- authenticate [state id msg]
  (let [client (get-in state [:clients id]) chunk (message/param msg 0)]
    (cond
      (or (:registered? client) (:account client)) (reply state id "907" "Already authenticated")
      (or (not ((:caps client) "sasl"))
          (not (or (:tls? client) (:allow-insecure-auth? state)))) (auth-failure state id)
      (= chunk "*") (reply (update-in state [:clients id] dissoc :sasl-buffer) id "906" "SASL aborted")
      (not (contains? client :sasl-buffer))
      (if (= chunk "PLAIN")
        (result (assoc-in state [:clients id :sasl-buffer] "") [[id (message/message "AUTHENTICATE" "+")]])
        (auth-failure state id))
      :else
      (let [buffer (str (:sasl-buffer client) (when-not (= chunk "+") chunk))]
        (cond
          (or (> (count chunk) 400) (empty? chunk) (> (count buffer) 8192)) (auth-failure state id)
          (= (count chunk) 400) (result (assoc-in state [:clients id :sasl-buffer] buffer) [])
          :else
          (try
            (let [decoder (doto (.newDecoder StandardCharsets/UTF_8) (.onMalformedInput CodingErrorAction/REPORT))
                  fields (str/split (str (.decode decoder (ByteBuffer/wrap (sasl/decode buffer)))) #"\x00" -1)
                  [authz username password] fields
                  key (when username (message/lower-case username))
                  hash (get-in state [:accounts key :password-hash])
                  hash (or hash (:dummy-password-hash state))
                  valid? (and (= 3 (count fields)) hash (sasl/password-matches? password hash)
                              (contains? (:accounts state) key)
                              (or (empty? authz) (= key (message/lower-case authz))))]
              (if valid?
                (let [state (-> state (assoc-in [:clients id :account] key)
                                (update-in [:clients id] dissoc :sasl-buffer))]
                  (reply state id "903" "SASL authentication successful"))
                (auth-failure state id)))
            (catch Exception _ (auth-failure state id))))))))

(defn- names [state id key]
  (if-let [{:keys [name members ops voices modes]} (get-in state [:channels key])]
    (if (and (or ((:flags modes) \s) ((:flags modes) \p)) (not (members id)))
      (reply state id "366" name "End of NAMES")
      (let [multi? ((get-in state [:clients id :caps]) "multi-prefix")
            nicks (sort (map #(str (when (ops %) "@") (when (and (voices %) (or multi? (not (ops %)))) "+")
                                   (get-in state [:clients % :nick])) members))]
        (result state (concat
                       (for [chunk (partition-all 8 nicks)]
                         [id (server-message state "353" [(get-in state [:clients id :nick]) "=" name (str/join " " chunk)])])
                       [[id (server-message state "366" [(get-in state [:clients id :nick]) name "End of NAMES"])]]))))
    (reply state id "366" key "End of NAMES")))

(defn- mask-matches? [mask source]
  (let [mask (message/casefold mask) source (message/casefold source) m (count mask) n (count source)]
    (loop [i 0 j 0 star -1 matched 0]
      (cond
        (= j n) (every? #{\*} (subs mask i))
        (and (< i m) (or (= \? (nth mask i)) (= (nth mask i) (nth source j)))) (recur (inc i) (inc j) star matched)
        (and (< i m) (= \* (nth mask i))) (recur (inc i) j i j)
        (and (>= star 0) (< matched n)) (recur (inc star) (inc matched) star (inc matched))
        :else false))))

(defn- join-one [state id channel supplied-key]
  (let [key (message/casefold channel) existing (get-in state [:channels key])
        current (get-in state [:clients id :channels])
        {:keys [modes members invited]} existing
        mask (message/format-prefix (prefix state id))
        matches? #(some (fn [pattern] (mask-matches? pattern mask)) (get-in modes [:lists %]))]
    (cond
      (not (message/valid-channel? channel)) (reply state id "403" channel "Invalid channel")
      (contains? current key) (result state [])
      (>= (count current) (:max-channels-per-user state)) (reply state id "405" channel "Too many channels")
      (and (nil? existing) (>= (count (:channels state)) (:max-channels state))) (reply state id "405" channel "Server channel limit")
      (and (get-in modes [:args \k]) (not= supplied-key (get-in modes [:args \k]))) (reply state id "475" channel "Bad channel key")
      (and (get-in modes [:args \l]) (>= (count members) (Long/parseLong (get-in modes [:args \l])))) (reply state id "471" channel "Channel full")
      (and (contains? (:flags modes) \i)
           (not (contains? invited id)) (not (matches? \I))) (reply state id "473" channel "Invite only")
      (and (matches? \b) (not (matches? \e))) (reply state id "474" channel "Banned")
      :else
      (let [state (cond-> state
                    (nil? existing) (assoc-in [:channels key] {:name channel :members #{} :ops #{id} :voices #{}
                                                               :invited #{} :topic "" :history []
                                                               :modes (assoc mode/empty-set :flags #{\n \t})}))
            state (-> state (update-in [:channels key :members] conj id)
                      (update-in [:channels key :invited] disj id)
                      (update-in [:clients id :channels] conj key))
            name (get-in state [:channels key :name])
            joined (to-many state (get-in state [:channels key :members]) (user-message state id "JOIN" [name]))
            topic (get-in state [:channels key :topic])
            topic-result (if (seq topic) (reply state id "332" name topic) (reply state id "331" name "No topic set"))]
        (combine (combine joined topic-result) (names state id key))))))

(defn- join [state id msg]
  (let [channels (str/split (message/param msg 0) #",") keys (str/split (message/param msg 1) #"," -1)]
    (reduce (fn [r [i channel]] (combine r (join-one (:state r) id channel (get keys i))))
            (result state []) (map-indexed vector channels))))

(defn- part [state id msg]
  (reduce (fn [r channel]
            (let [state (:state r) key (message/casefold channel) ch (get-in state [:channels key])]
              (combine r (if-not (contains? (:members ch) id)
                           (reply state id "442" channel "Not on channel")
                           (let [sent (to-many state (:members ch) (user-message state id "PART" [(:name ch) (message/param msg 1)]))]
                             (assoc sent :state (remove-from-channel state id key)))))))
          (result state []) (str/split (message/param msg 0) #",")))

(defn- chat [state id msg]
  (let [target (message/param msg 0) text (message/param msg 1) key (message/casefold target)
        tagmsg? (= "TAGMSG" (:command msg))
        channel? (or (str/starts-with? target "#") (str/starts-with? target "&"))
        channel (get-in state [:channels key])
        recipient (when-not channel? (registered-nick-id state target))
        error (cond
                (or (empty? target) (and (not tagmsg?) (< (count (:params msg)) 2))) ["461" (:command msg) "Need target and text"]
                (and (not tagmsg?) (empty? text)) ["412" "No text to send"]
                (and tagmsg? (not ((get-in state [:clients id :caps]) "message-tags"))) ["421" "TAGMSG" "Capability not enabled"]
                (and channel? (nil? channel)) ["403" target "No such channel"]
                (and channel? (not (contains? (:members channel) id)) (get-in channel [:modes :flags])
                     ((get-in channel [:modes :flags]) \n)) ["404" target "Cannot send to channel"]
                (and channel? ((get-in channel [:modes :flags]) \m)
                     (not (or ((:ops channel) id) ((:voices channel) id)))) ["404" target "Channel is moderated"]
                (and (not channel?) (nil? recipient)) ["401" target "No such nick"])]
    (if error
      (if (= (:command msg) "NOTICE") (result state []) (apply reply state id error))
      (let [state (update state :sequence inc)
            tags (if ((get-in state [:clients id :caps]) "message-tags")
                   (into {} (filter #(str/starts-with? (clojure.core/key %) "+") (:tags msg))) {})
            tags (assoc tags "time" (str (:now state)) "msgid" (str (:instance-id state) "-" (:sequence state)))
            tags (cond-> tags (get-in state [:clients id :account]) (assoc "account" (get-in state [:clients id :account])))
            outgoing (assoc (user-message state id (:command msg)
                                          (cond-> [(if channel? (:name channel) (get-in state [:clients recipient :nick]))]
                                            (not tagmsg?) (conj text))) :tags tags)
            recipients (if channel? (disj (:members channel) id) #{recipient})
            recipients (cond-> recipients ((get-in state [:clients id :caps]) "echo-message") (conj id))
            recipients (if tagmsg? (set (filter #((get-in state [:clients % :caps]) "message-tags") recipients)) recipients)
            state (if (and channel? (not tagmsg?))
                    (update-in state [:channels key :history]
                               #(vec (take-last (:history-limit state) (conj % {:time (:now state) :message outgoing})))) state)
            r (to-many state recipients outgoing)]
        (if (and recipient (get-in state [:clients recipient :away]) (= (:command msg) "PRIVMSG"))
          (combine r (reply state id "301" target (get-in state [:clients recipient :away]))) r)))))

(defn- topic [state id msg]
  (let [key (message/casefold (message/param msg 0)) channel (get-in state [:channels key])]
    (cond
      (nil? channel) (reply state id "403" (message/param msg 0) "No such channel")
      (not ((:members channel) id)) (reply state id "442" (:name channel) "Not on channel")
      (= 1 (count (:params msg))) (if (seq (:topic channel)) (reply state id "332" (:name channel) (:topic channel))
                                      (reply state id "331" (:name channel) "No topic set"))
      (and ((get-in channel [:modes :flags]) \t) (not ((:ops channel) id)))
      (reply state id "482" (:name channel) "Channel operator required")
      :else (to-many (assoc-in state [:channels key :topic] (message/param msg 1)) (:members channel)
                     (user-message state id "TOPIC" [(:name channel) (message/param msg 1)])))))

(def channel-mode-types
  (merge (zipmap [\i \m \n \p \s \t] (repeat :flag))
         (zipmap [\k \l] (repeat :argument)) (zipmap [\b \e \I] (repeat :list))))

(defn- apply-channel-mode [state id key change]
  (let [{:keys [mode add? arg]} change channel (get-in state [:channels key])]
    (cond
      (#{\o \v} mode)
      (if-let [target (registered-nick-id state (or arg ""))]
        (if ((:members channel) target)
          [(update-in state [:channels key (if (= mode \o) :ops :voices)] (if add? conj disj) target) change]
          (throw (ex-info "Mode target is not on channel" {})))
        (throw (ex-info "Missing mode target" {})))
      (and (= mode \l) add? (not (and arg (re-matches #"[1-9][0-9]{0,5}" arg))))
      (throw (ex-info "Invalid channel limit" {}))
      (and (#{\b \e \I} mode) add? (>= (count (get-in channel [:modes :lists mode])) 100))
      (throw (ex-info "Channel list is full" {}))
      (and (= mode \k) add? (or (empty? arg) (re-find #"[ ,:]" arg)))
      (throw (ex-info "Invalid channel key" {}))
      :else [(update-in state [:channels key :modes] mode/apply-change change channel-mode-types) change])))

(defn- channel-mode [state id msg]
  (let [target (message/param msg 0) key (message/casefold target)
        channel (get-in state [:channels key]) modes (message/param msg 1)]
    (cond
      (nil? channel) (reply state id "403" target "No such channel")
      (not ((:members channel) id)) (reply state id "442" target "Not on channel")
      (empty? modes) (apply reply state id "324" (:name channel)
                            (str/split (mode/format-set (:modes channel)) #" "))
      (and (#{"b" "+b" "e" "+e" "I" "+I"} modes) (= 2 (count (:params msg))))
      (let [ch (last modes) [entry-code end-code] (case ch \b ["367" "368"] \e ["348" "349"] \I ["346" "347"])]
        (result state (concat
                       (for [entry (sort (get-in channel [:modes :lists ch]))]
                         [id (server-message state entry-code [(get-in state [:clients id :nick]) (:name channel) entry])])
                       [[id (server-message state end-code [(get-in state [:clients id :nick]) (:name channel) "End of list"])]])))
      (not ((:ops channel) id)) (reply state id "482" target "Channel operator required")
      :else
      (try
        (let [changes (mode/parse modes (drop 2 (:params msg)))
              [state applied] (reduce (fn [[s cs] change]
                                        (let [[s change] (apply-channel-mode s id key change)] [s (conj cs change)]))
                                      [state []] changes)
              [mode-text args] (mode/format-changes applied)]
          (to-many state (:members channel) (user-message state id "MODE" (into [(:name channel) mode-text] args))))
        (catch clojure.lang.ExceptionInfo _ (reply state id "472" modes "Invalid or unsupported mode"))))))

(defn- kick [state id msg]
  (let [key (message/casefold (message/param msg 0)) ch (get-in state [:channels key])
        target (registered-nick-id state (message/param msg 1))]
    (cond
      (nil? ch) (reply state id "403" (message/param msg 0) "No such channel")
      (not ((:ops ch) id)) (reply state id "482" (:name ch) "Channel operator required")
      (not ((:members ch) target)) (reply state id "441" (message/param msg 1) (:name ch) "Not on channel")
      :else (assoc (to-many state (:members ch) (user-message state id "KICK"
                                                              [(:name ch) (get-in state [:clients target :nick])
                                                               (if (> (count (:params msg)) 2) (message/param msg 2) (get-in state [:clients id :nick]))]))
                   :state (remove-from-channel state target key)))))

(defn- invite [state id msg]
  (let [key (message/casefold (message/param msg 1)) ch (get-in state [:channels key])
        target (registered-nick-id state (message/param msg 0))]
    (cond
      (nil? ch) (reply state id "403" (message/param msg 1) "No such channel")
      (not ((:ops ch) id)) (reply state id "482" (:name ch) "Channel operator required")
      (nil? target) (reply state id "401" (message/param msg 0) "No such nick")
      ((:members ch) target) (reply state id "443" (message/param msg 0) (:name ch) "Already on channel")
      :else (let [state (update-in state [:channels key :invited] conj target)]
              (combine (reply state id "341" (message/param msg 0) (:name ch))
                       (to-many state [target] (user-message state id "INVITE" [(message/param msg 0) (:name ch)])))))))

(defn- chathistory [state id msg]
  (let [[subcommand target & rest] (:params msg) key (message/casefold (or target ""))
        channel (get-in state [:channels key]) capabilities (get-in state [:clients id :caps])]
    (cond
      (not (and (capabilities "draft/chathistory") (capabilities "batch"))) (reply state id "421" "CHATHISTORY" "Capability not enabled")
      (not (contains? (:members channel) id)) (reply state id "442" (or target "*") "Not on channel")
      :else
      (try
        (let [limit (Long/parseLong (or (last rest) ""))
              _ (when (> limit 100) (throw (ex-info "History response limit is 100" {})))
              {:keys [entries]} (history/select-history (:history channel) subcommand (vec (butlast rest)) limit)
              batch (str "history-" (:sequence state))
              messages (concat [(server-message state "BATCH" [(str "+" batch) "chathistory" (:name channel)])]
                               (map #(assoc-in (:message %) [:tags "batch"] batch) entries)
                               [(server-message state "BATCH" [(str "-" batch)])])]
          (result (update state :sequence inc) (mapv #(vector id %) messages)))
        (catch Exception _ (reply state id "461" "CHATHISTORY" "Invalid history request"))))))

(defn- whois [state id msg]
  (let [nick (message/trailing msg) target (registered-nick-id state nick) user (get-in state [:clients target])]
    (if-not (:registered? user)
      (reply state id "401" nick "No such nick")
      (let [visible (for [key (:channels user)
                          :let [ch (get-in state [:channels key])]
                          :when (or (not (some (get-in ch [:modes :flags]) [\s \p])) ((:members ch) id))]
                      (str (when ((:ops ch) target) "@") (:name ch)))
            r (combine (reply state id "311" (:nick user) (:user user) (:host user) "*" (:realname user))
                       (reply state id "312" (:nick user) (:name state) (:network state)))
            r (if (seq visible) (combine r (reply state id "319" (:nick user) (str/join " " visible))) r)
            r (if (:account user) (combine r (reply state id "330" (:nick user) (:account user) "is logged in as")) r)]
        (combine r (reply state id "318" (:nick user) "End of WHOIS"))))))

(defn- handle-registered [state id msg]
  (case (:command msg)
    "JOIN" (join state id msg)
    "PART" (part state id msg)
    ("PRIVMSG" "NOTICE" "TAGMSG") (chat state id msg)
    "TOPIC" (topic state id msg)
    "NAMES" (names state id (message/casefold (message/param msg 0)))
    "MODE" (channel-mode state id msg)
    "KICK" (kick state id msg)
    "INVITE" (invite state id msg)
    "CHATHISTORY" (chathistory state id msg)
    "WHOIS" (whois state id msg)
    "WHO" (let [key (message/casefold (message/param msg 0)) ch (get-in state [:channels key])
                members (if (and ch (or (not (some (get-in ch [:modes :flags]) [\s \p])) ((:members ch) id))) (:members ch) [])]
            (result state (concat
                           (for [member members :let [user (get-in state [:clients member])]]
                             [id (server-message state "352" [(get-in state [:clients id :nick]) (:name ch) (:user user) (:host user)
                                                              (:name state) (:nick user) (if (:away user) "G" "H")
                                                              (str "0 " (:realname user))])])
                           [[id (server-message state "315" [(get-in state [:clients id :nick]) (message/param msg 0) "End of WHO"])]])))
    "LIST" (result state (concat
                          (for [[_ ch] (:channels state)
                                :when (or (not (some (get-in ch [:modes :flags]) [\s \p])) ((:members ch) id))]
                            [id (server-message state "322" [(get-in state [:clients id :nick]) (:name ch) (str (count (:members ch))) (:topic ch)])])
                          [[id (server-message state "323" [(get-in state [:clients id :nick]) "End of LIST"])]]))
    "AWAY" (if (seq (message/param msg 0))
             (reply (assoc-in state [:clients id :away] (message/param msg 0)) id "306" "You are away")
             (reply (update-in state [:clients id] dissoc :away) id "305" "You are no longer away"))
    "MOTD" (result state (concat
                          [[id (server-message state "375" [(get-in state [:clients id :nick]) "Message of the day"])]]
                          (for [line (str/split-lines (:motd state))]
                            [id (server-message state "372" [(get-in state [:clients id :nick]) line])])
                          [[id (server-message state "376" [(get-in state [:clients id :nick]) "End of MOTD"])]]))
    "VERSION" (reply state id "351" "clojure-libs-irc" (:name state) "Staged port")
    "TIME" (reply state id "391" (:name state) (str (:now state)))
    "ISON" (reply state id "303" (str/join " " (for [nick (:params msg) :when (registered-nick-id state nick)] nick)))
    (reply state id "421" (:command msg) "Unknown or unported command")))

(defn- route-command [state id msg]
  (let [client (get-in state [:clients id])]
    (case (:command msg)
      "CAP" (cap state id msg)
      "AUTHENTICATE" (authenticate state id msg)
      "PASS" (if (:registered? client) (reply state id "462" "Already registered")
                 (result (assoc-in state [:clients id :pass-ok?]
                                   (or (nil? (:password-hash state))
                                       (and (or (:tls? client) (:allow-insecure-auth? state))
                                            (sasl/password-matches? (message/param msg 0) (:password-hash state))))) []))
      "NICK" (let [nick (message/param msg 0) other (nick-id state nick)]
               (cond
                 (not (message/valid-nick? nick)) (reply state id "432" nick "Invalid nickname")
                 (and other (not= other id)) (reply state id "433" nick "Nickname in use")
                 :else (let [msg (user-message state id "NICK" [nick])
                             recipients (if (:registered? client) (conj (common-peers state id) id) #{})]
                         (to-many (assoc-in state [:clients id :nick] nick) recipients msg))))
      "USER" (cond
               (:registered? client) (reply state id "462" "Already registered")
               (or (not= 4 (count (:params msg)))
                   (not (re-matches #"[A-Za-z0-9._-]{1,16}" (message/param msg 0))))
               (reply state id "461" "USER" "Invalid USER parameters")
               :else (result (update-in state [:clients id] assoc :user (message/param msg 0) :realname (message/param msg 3)) []))
      "PING" (if (empty? (message/param msg 0)) (reply state id "409" "No origin")
                 (to-many state [id] (server-message state "PONG" [(:name state) (message/param msg 0)])))
      "PONG" (result state [])
      "QUIT" (disconnect state id (if (seq (message/param msg 0)) (message/param msg 0) "Client quit"))
      (if-not (:registered? client) (reply state id "451" "Register first")
              (handle-registered state id msg)))))

(defn route [state id msg]
  (if-not (contains? (:clients state) id)
    (result state [])
    (if (:prefix msg)
      (disconnect state id "Client supplied a prefix")
      (let [r (route-command state id msg)
            r (if (or ((:close r) id) (not (get-in r [:state :clients id]))) r
                  (combine r (register (:state r) id)))]
        (try
          (doseq [[to msg] (:send r)]
            (message/format (render msg (get-in r [:state :clients to :caps] #{}))))
          r
          (catch clojure.lang.ExceptionInfo _
            (reply state id "417" "Result exceeds IRC byte limit")))))))
