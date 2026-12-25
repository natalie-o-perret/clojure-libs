(ns clojure-libs.protocols.irc.router
  "Pure IRC server routing. Network code applies the returned sends and closes."
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.mode :as mode]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server.capabilities :as capabilities]
            [clojure-libs.protocols.irc.server.commands :as commands]
            [clojure-libs.protocols.irc.server.history :as server-history]
            [clojure-libs.protocols.irc.server.state :as state
             :refer [result reply combine to-many user-message common-peers remove-from-channel
                     registered-nick-id mask-matches?]])
  (:import [java.nio ByteBuffer]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.time Instant]))

(def caps capabilities/supported)
(def initial-state state/initial-state)
(def add-client state/add-client)
(def nick-id state/nick-id)
(def prefix state/prefix)
(def server-message state/server-message)
(def render capabilities/render)
(def disconnect state/disconnect)

(defn- register [state id]
  (let [{:keys [nick user registered? cap? pass-ok? account]} (get-in state [:clients id])]
    (cond
      (or registered? cap? (nil? nick) (nil? user)) (result state [])
      (not pass-ok?) (assoc (reply state id "464" "Password incorrect") :close #{id})
      (and (:require-auth? state) (not account)) (assoc (reply state id "464" "Authentication required") :close #{id})
      :else
      (let [state (assoc-in state [:clients id :registered?] true)
            tokens [(str "NETWORK=" (:network state)) "CASEMAPPING=rfc1459" "CHANTYPES=#&" "PREFIX=(qaohv)~&@%+"
                    "CHANMODES=beI,k,l,imnpst"
                    "NICKLEN=30" "CHANNELLEN=50" (str "MAXCHANNELS=" (:max-channels-per-user state)) "MAXBANS=100"
                    "MONITOR=100" "CHATHISTORY=100" "MSGREFTYPES=timestamp,msgid" "TARGMAX=PRIVMSG:32,NOTICE:32,TAGMSG:32"]
            welcome (result state [[id (server-message state "001" [nick (str "Welcome to " (:network state) " " nick)])]
                                   [id (server-message state "002" [nick (str "Your host is " (:name state))])]
                                   [id (server-message state "003" [nick (str "This server was created " (:started-at state))])]
                                   [id (server-message state "004" [nick (:name state) "clojure-libs-irc" "iowrxzWgB" "beIqaohvklimnpst"])]])
            welcome (reduce combine welcome (map #(apply reply state id "005" (concat (str/split % #" ") ["are supported"]))
                                                 (state/chunks tokens " " 350)))]
        (reduce combine [welcome (commands/lusers state id) (commands/motd state id) (state/monitor-event state nick id)])))))

(defn- auth-failure
  ([state id] (auth-failure state id "904" "SASL authentication failed"))
  ([state id code text]
   (let [state (-> state (update-in [:clients id :auth-attempts] inc)
                   (update-in [:clients id] dissoc :sasl-buffer))]
     (cond-> (reply state id code text)
       (>= (get-in state [:clients id :auth-attempts]) 3) (assoc :close #{id})))))

(defn- authenticate [state id msg]
  (let [client (get-in state [:clients id]) chunk (message/param msg 0)]
    (cond
      (:account client) (reply state id "907" "Already authenticated")
      (or (not ((:caps client) "sasl"))
          (not (or (:tls? client) (:allow-insecure-auth? state)))) (auth-failure state id)
      (= chunk "*") (reply (update-in state [:clients id] dissoc :sasl-buffer) id "906" "SASL aborted")
      (not (contains? client :sasl-buffer))
      (if (= (message/upper-case chunk) "PLAIN")
        (result (assoc-in state [:clients id :sasl-buffer] "") [[id (message/message "AUTHENTICATE" "+")]])
        (combine (reply state id "908" "PLAIN" "are available SASL mechanisms") (auth-failure state id)))
      :else
      (let [buffer (str (:sasl-buffer client) (when-not (= chunk "+") chunk))]
        (cond
          (or (> (count chunk) 400) (empty? chunk) (> (count buffer) 4096)) (auth-failure state id "905" "SASL message too long")
          (= (count chunk) 400) (result (assoc-in state [:clients id :sasl-buffer] buffer) [])
          :else
          (try
            (let [decoder (doto (.newDecoder StandardCharsets/UTF_8) (.onMalformedInput CodingErrorAction/REPORT))
                  decoded (sasl/decode buffer)
                  _ (when-not (= buffer (sasl/encode decoded)) (throw (ex-info "Noncanonical SASL base64" {})))
                  fields (str/split (str (.decode decoder (ByteBuffer/wrap decoded))) #"\x00" -1)
                  [authz username password] fields
                  key (when username (message/lower-case username))
                  hash (get-in state [:accounts key :password-hash])
                  hash (or hash (:dummy-password-hash state))
                  valid? (and (= 3 (count fields)) hash (sasl/password-matches? password hash)
                              (contains? (:accounts state) key)
                              (or (empty? authz) (= key (message/lower-case authz))))]
              (if valid?
                (let [account (get-in state [:accounts key])
                      authenticated (cond-> (-> state (assoc-in [:clients id :account] (:name account key))
                                                (update-in [:clients id :user-modes] conj \r)
                                                (update-in [:clients id] dissoc :sasl-buffer))
                                      (seq (:host account)) (assoc-in [:clients id :host] (:host account)))
                      client (get-in authenticated [:clients id])
                      mask (str (:nick client "*") "!" (:user client "*") "@" (:host client))]
                  (reduce combine [(capabilities/identity-change state authenticated id)
                                   (reply authenticated id "900" mask (:account client) (str "You are now logged in as " (:account client)))
                                   (reply authenticated id "903" "SASL authentication successful")]))
                (auth-failure state id)))
            (catch Exception _ (auth-failure state id))))))))

(defn- names [state id key]
  (if-let [{:keys [name members modes] :as channel} (get-in state [:channels key])]
    (if (and (or ((:flags modes) \s) ((:flags modes) \p)) (not (members id)))
      (reply state id "366" name "End of NAMES")
      (let [multi? (state/cap? state id "multi-prefix") userhost? (state/cap? state id "userhost-in-names")
            nicks (sort (map #(let [roles (state/role-prefix channel %)]
                                (str (if multi? roles (subs roles 0 (min 1 (count roles))))
                                     (if userhost? (message/format-prefix (prefix state %)) (get-in state [:clients % :nick])))) members))]
        (result state (concat
                       (for [chunk (state/chunks nicks " " 350)]
                         [id (server-message state "353" [(get-in state [:clients id :nick]) "=" name chunk])])
                       [[id (server-message state "366" [(get-in state [:clients id :nick]) name "End of NAMES"])]]))))
    (reply state id "366" key "End of NAMES")))

(defn- topic-reply [state id key]
  (let [{:keys [name topic topic-set-by topic-set-at]} (get-in state [:channels key])]
    (if (seq topic)
      (cond-> (reply state id "332" name topic)
        topic-set-by (combine (reply state id "333" name topic-set-by (str (.getEpochSecond ^Instant topic-set-at)))))
      (reply state id "331" name "No topic set"))))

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
                    (nil? existing) (assoc-in [:channels key] {:name channel :members #{} :ops #{id} :voices #{} :owners #{} :admins #{} :halfops #{}
                                                               :invited #{} :topic "" :history [] :created-at (:now state)
                                                               :modes (assoc mode/empty-set :flags #{\n \t})}))
            state (-> state (update-in [:channels key :members] conj id)
                      (update-in [:channels key :invited] disj id)
                      (update-in [:clients id :channels] conj key))
            name (get-in state [:channels key :name])
            joined (result state (for [recipient (get-in state [:channels key :members])]
                                   [recipient (capabilities/join-message state id recipient name)]))
            joined (combine joined (topic-reply state id key))]
        (if (state/cap? state id "no-implicit-names") joined (combine joined (names state id key)))))))

(defn- join [state id msg]
  (cond
    (empty? (:params msg)) (reply state id "461" "JOIN" "Need a channel list")
    (= "0" (message/param msg 0))
    (reduce (fn [r key]
              (let [state (:state r) channel (get-in state [:channels key])
                    sent (to-many state (:members channel) (user-message state id "PART" [(:name channel)]))]
                (combine r (assoc sent :state (remove-from-channel state id key)))))
            (result state []) (sort (get-in state [:clients id :channels])))
    :else (let [channels (str/split (message/param msg 0) #",") keys (str/split (message/param msg 1) #"," -1)]
            (reduce (fn [r [i channel]] (combine r (join-one (:state r) id channel (get keys i))))
                    (result state []) (map-indexed vector channels)))))

(defn- part [state id msg]
  (reduce (fn [r channel]
            (let [state (:state r) key (message/casefold channel) ch (get-in state [:channels key])]
              (combine r (if-not (contains? (:members ch) id)
                           (reply state id "442" channel "Not on channel")
                           (let [sent (to-many state (:members ch) (user-message state id "PART" [(:name ch) (message/param msg 1)]))]
                             (assoc sent :state (remove-from-channel state id key)))))))
          (result state []) (str/split (message/param msg 0) #",")))

(defn- chat-one [state id msg]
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
                     (empty? (state/role-prefix channel id))) ["404" target "Channel is moderated"]
                (and (not channel?) (nil? recipient)) ["401" target "No such nick"])]
    (if error
      (if (= (:command msg) "NOTICE") (result state []) (apply reply state id error))
      (let [state (update state :sequence inc)
            tags (if ((get-in state [:clients id :caps]) "message-tags")
                   (into {} (filter #(str/starts-with? (clojure.core/key %) "+") (:tags msg))) {})
            tags (assoc tags "time" (state/server-time (:now state)) "msgid" (str (:instance-id state) "-" (:sequence state)))
            tags (cond-> tags (get-in state [:clients id :account]) (assoc "account" (get-in state [:clients id :account])))
            outgoing (assoc (user-message state id (:command msg)
                                          (cond-> [(if channel? (:name channel) (get-in state [:clients recipient :nick]))]
                                            (not tagmsg?) (conj text))) :tags tags)
            self? (and (not channel?) (= recipient id))
            recipients (if channel? (disj (:members channel) id) (if self? #{} #{recipient}))
            recipients (cond-> recipients (state/cap? state id "echo-message") (conj id))
            recipients (if tagmsg? (set (filter #((get-in state [:clients % :caps]) "message-tags") recipients)) recipients)
            entry {:time (Instant/ofEpochMilli (.toEpochMilli ^Instant (:now state))) :message outgoing}
            state (cond
                    tagmsg? state
                    channel? (update-in state [:channels key :history] #(vec (take-last (:history-limit state) (conj % entry))))
                    :else (cond-> (state/append-private state id (get-in state [:clients recipient :nick]) entry)
                            (not self?) (state/append-private recipient (get-in state [:clients id :nick]) entry)))
            r (cond-> (to-many state recipients outgoing)
                (and self? (or (not tagmsg?) (state/cap? state id "message-tags"))) (assoc :immediate [[id outgoing]]))]
        (if (and recipient (get-in state [:clients recipient :away]) (= (:command msg) "PRIVMSG"))
          (combine r (reply state id "301" target (get-in state [:clients recipient :away]))) r)))))

(defn- chat [state id msg]
  (let [targets (second (reduce (fn [[seen targets] target]
                                  (let [key (message/casefold target)]
                                    (if (contains? seen key) [seen targets]
                                        [(conj seen key) (conj targets target)])))
                                [#{} []] (str/split (message/param msg 0) #",")))]
    (if (> (count targets) 32)
      (if (= "NOTICE" (:command msg)) (result state []) (reply state id "407" (message/param msg 0) "Too many targets"))
      (reduce (fn [r target] (combine r (chat-one (:state r) id (assoc-in msg [:params 0] target)))) (result state []) targets))))

(defn- topic [state id msg]
  (let [key (message/casefold (message/param msg 0)) channel (get-in state [:channels key])]
    (cond
      (nil? channel) (reply state id "403" (message/param msg 0) "No such channel")
      (not ((:members channel) id)) (reply state id "442" (:name channel) "Not on channel")
      (= 1 (count (:params msg))) (topic-reply state id key)
      (and ((get-in channel [:modes :flags]) \t) (not (state/channel-oper? channel id)))
      (reply state id "482" (:name channel) "Channel operator required")
      :else (to-many (update-in state [:channels key] assoc :topic (message/param msg 1)
                                :topic-set-by (message/format-prefix (prefix state id)) :topic-set-at (:now state)) (:members channel)
                     (user-message state id "TOPIC" [(:name channel) (message/param msg 1)])))))

(def channel-mode-types mode/channel-types)

(defn- apply-channel-mode [state _id key change]
  (let [{:keys [mode add? arg]} change channel (get-in state [:channels key])]
    (cond
      (#{\q \a \o \h \v} mode)
      (if-let [target (registered-nick-id state (or arg ""))]
        (if ((:members channel) target)
          (let [field (second (first (filter #(= mode (first %)) state/role-fields)))
                current (get channel field #{}) next ((if add? conj disj) current target)]
            [(assoc-in state [:channels key field] next) (when (not= current next) change)])
          (throw (ex-info "Mode target is not on channel" {})))
        (throw (ex-info "Missing mode target" {})))
      (and (= mode \l) add? (not (and arg (re-matches #"[1-9][0-9]{0,5}" arg))))
      (throw (ex-info "Invalid channel limit" {}))
      (and (#{\b \e \I} mode) add? (not (contains? (get-in channel [:modes :lists mode]) arg))
           (>= (count (get-in channel [:modes :lists mode])) 100))
      (throw (ex-info "Channel list is full" {}))
      (and (= mode \k) add? (or (empty? arg) (re-find #"[ ,:]" arg)))
      (throw (ex-info "Invalid channel key" {}))
      :else (let [changed (update-in state [:channels key :modes] mode/apply-change change channel-mode-types)]
              [changed (when (not= state changed) change)]))))

(defn- channel-mode [state id msg]
  (let [target (message/param msg 0) key (message/casefold target)
        channel (get-in state [:channels key]) modes (message/param msg 1)]
    (cond
      (nil? channel) (reply state id "403" target "No such channel")
      (not ((:members channel) id)) (reply state id "442" target "Not on channel")
      (empty? modes) (combine (apply reply state id "324" (:name channel) (str/split (mode/format-set (:modes channel)) #" "))
                              (reply state id "329" (:name channel) (str (.getEpochSecond ^Instant (:created-at channel)))))
      (and (#{"b" "+b" "e" "+e" "I" "+I"} modes) (= 2 (count (:params msg))))
      (let [ch (last modes) [entry-code end-code] (case ch \b ["367" "368"] \e ["348" "349"] \I ["346" "347"])]
        (result state (concat
                       (for [entry (sort (get-in channel [:modes :lists ch]))]
                         [id (server-message state entry-code [(get-in state [:clients id :nick]) (:name channel) entry])])
                       [[id (server-message state end-code [(get-in state [:clients id :nick]) (:name channel) "End of list"])]])))
      (not (or (state/channel-oper? channel id) (state/oper? state id))) (reply state id "482" target "Channel operator required")
      :else
      (try
        (let [changes (mode/parse modes (drop 2 (:params msg)))
              [state applied] (reduce (fn [[s cs] change]
                                        (let [[s change] (apply-channel-mode s id key change)] [s (cond-> cs change (conj change))]))
                                      [state []] changes)
              [mode-text args] (mode/format-changes applied)]
          (if (seq applied) (to-many state (:members channel) (user-message state id "MODE" (into [(:name channel) mode-text] args))) (result state [])))
        (catch clojure.lang.ExceptionInfo _ (reply state id "472" modes "Invalid or unsupported mode"))))))

(defn- kick [state id msg]
  (let [key (message/casefold (message/param msg 0)) ch (get-in state [:channels key])
        target (registered-nick-id state (message/param msg 1))]
    (cond
      (nil? ch) (reply state id "403" (message/param msg 0) "No such channel")
      (not (contains? (:members ch) id)) (reply state id "442" (:name ch) "Not on channel")
      (not (state/channel-oper? ch id)) (reply state id "482" (:name ch) "Channel operator required")
      (not ((:members ch) target)) (reply state id "441" (message/param msg 1) (:name ch) "Not on channel")
      :else (assoc (to-many state (:members ch) (user-message state id "KICK"
                                                              [(:name ch) (get-in state [:clients target :nick])
                                                               (if (> (count (:params msg)) 2) (message/param msg 2) (get-in state [:clients id :nick]))]))
                   :state (remove-from-channel state target key)))))

(defn- invite [state id msg]
  (let [key (message/casefold (message/param msg 1)) ch (get-in state [:channels key])
        target (registered-nick-id state (message/param msg 0))]
    (cond
      (not (message/valid-channel? (message/param msg 1))) (reply state id "403" (message/param msg 1) "Invalid channel")
      (and ch (not (contains? (:members ch) id))) (reply state id "442" (:name ch) "Not on channel")
      (and (contains? (get-in ch [:modes :flags]) \i) (not (state/channel-oper? ch id))) (reply state id "482" (:name ch) "Channel operator required")
      (nil? target) (reply state id "401" (message/param msg 0) "No such nick")
      (contains? (:members ch) target) (reply state id "443" (message/param msg 0) (:name ch) "Already on channel")
      :else (let [state (cond-> state ch (update-in [:channels key :invited] conj target))
                  channel (or (:name ch) (message/param msg 1))
                  recipients (conj (set (filter #(and (not= id %) (state/cap? state % "invite-notify")) (:members ch))) target)]
              (combine (reply state id "341" (message/param msg 0) channel)
                       (to-many state recipients (user-message state id "INVITE" [(message/param msg 0) channel])))))))

(defn- handle-registered [state id msg]
  (case (:command msg)
    "JOIN" (join state id msg)
    "PART" (part state id msg)
    ("PRIVMSG" "NOTICE" "TAGMSG") (chat state id msg)
    "TOPIC" (topic state id msg)
    "NAMES" (reduce combine (result state [])
                    (map #(names state id %)
                         (if (seq (:params msg)) (map message/casefold (str/split (message/param msg 0) #","))
                             (sort (get-in state [:clients id :channels])))))
    "MODE" (cond
             (empty? (:params msg)) (reply state id "461" "MODE" "Need a target")
             (or (str/starts-with? (message/param msg 0) "#") (str/starts-with? (message/param msg 0) "&")) (channel-mode state id msg)
             :else (commands/user-mode state id msg))
    "KICK" (kick state id msg)
    "INVITE" (invite state id msg)
    "CHATHISTORY" (server-history/handle state id msg)
    "LIST" (result state (concat
                          [[id (server-message state "321" [(get-in state [:clients id :nick]) "Channel" "Users Name"])]]
                          (for [[_ ch] (:channels state)
                                :when (or (not (some (get-in ch [:modes :flags]) [\s \p])) ((:members ch) id))]
                            [id (server-message state "322" [(get-in state [:clients id :nick]) (:name ch) (str (count (:members ch))) (:topic ch)])])
                          [[id (server-message state "323" [(get-in state [:clients id :nick]) "End of LIST"])]]))
    (commands/handle state id msg)))

(defn- route-command [state id msg]
  (let [client (get-in state [:clients id])]
    (case (:command msg)
      "CAP" (capabilities/handle state id msg)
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
                 :else (let [msg (user-message state id "NICK" [nick]) old-nick (:nick client)
                             recipients (if (:registered? client) (conj (common-peers state id) id) #{})
                             state (cond-> state (and (:registered? client) (not= nick old-nick)) (state/remember-user id))
                             state (assoc-in state [:clients id :nick] nick)
                             sent (to-many state recipients msg)]
                         (if (and (:registered? client) (not= (message/casefold nick) (message/casefold old-nick)))
                           (reduce combine [sent (state/monitor-event state old-nick nil) (state/monitor-event state nick id)]) sent))))
      "USER" (cond
               (:registered? client) (reply state id "462" "Already registered")
               (or (not= 4 (count (:params msg)))
                   (not (re-matches #"[A-Za-z0-9._-]{1,16}" (message/param msg 0))))
               (reply state id "461" "USER" "Invalid USER parameters")
               :else (result (update-in state [:clients id] assoc :user (message/param msg 0) :realname (message/param msg 3)) []))
      "PING" (if (empty? (message/param msg 0)) (reply state id "409" "No origin")
                 (to-many state [id] (server-message state "PONG" [(:name state) (message/param msg 0)])))
      "PONG" (result state [])
      "QUIT" (let [reason (if (seq (message/param msg 0)) (message/param msg 0) "Client quit")]
               (combine (to-many state [id] (server-message state "ERROR" [reason])) (disconnect state id reason)))
      (if-not (:registered? client) (reply state id "451" "Register first")
              (handle-registered state id msg)))))

(defn route [state id msg]
  (if-not (contains? (:clients state) id)
    (result state [])
    (if (:prefix msg)
      (disconnect state id "Client supplied a prefix")
      (try
        (message/format msg)
        (let [before state state (assoc-in state [:clients id :last-active] (:now state))
              r (route-command state id msg)
              r (if (or ((:close r) id) (not (get-in r [:state :clients id]))) r
                    (combine r (register (:state r) id)))]
          (capabilities/finish-result before id msg r))
        (catch clojure.lang.ExceptionInfo _
          (capabilities/finish-result state id msg (reply state id "417" "Result exceeds IRC byte limit")))))))
