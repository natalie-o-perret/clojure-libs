(ns clojure-libs.protocols.irc.client
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(def default-caps
  ["server-time" "message-tags" "batch" "echo-message" "multi-prefix" "away-notify"
   "extended-join" "chghost" "setname" "account-tag" "draft/chathistory" "labeled-response"
   "userhost-in-names" "invite-notify" "account-notify" "standard-replies" "extended-monitor"])

(defn on! [client command handler]
  (swap! (:handlers client) update (message/upper-case command) (fnil conj []) handler)
  client)

(defn send! [client msg]
  (when (:prefix msg) (throw (ex-info "Clients cannot supply a message prefix" {})))
  (when (and (#{"PASS" "AUTHENTICATE" "OPER"} (message/upper-case (:command msg)))
             (not (or (get-in client [:config :tls?]) (get-in client [:config :allow-insecure-auth?]))))
    (throw (ex-info "Credentials require TLS or explicit :allow-insecure-auth?" {})))
  (if-let [peer (:peer @(:state client))]
    (transport/send! peer msg)
    (throw (ex-info "IRC client is not connected" {}))))

(defn send-command! [client command & params]
  (send! client (apply message/message command params)))

(defn receive!
  ([client] (receive! client 10000))
  ([client timeout-ms] (.poll ^ArrayBlockingQueue (:messages client) (long timeout-ms) TimeUnit/MILLISECONDS)))

(defn- cap-end! [client]
  (swap! (:state client) assoc :cap-phase :done)
  (send-command! client "CAP" "END"))

(defn- cap-tokens [text]
  (into {} (for [token (remove empty? (str/split text #" +"))
                 :let [[name value] (str/split token #"=" 2)]]
             (do (when-not (re-matches #"-?[a-z0-9][a-z0-9./-]{0,63}" name)
                   (throw (ex-info "Invalid capability name" {})))
                 [name (or value "")]))))

(defn- wanted [client]
  (let [{:keys [advertised caps cap-pending]} @(:state client) config (:config client)
        pending (into #{} cat cap-pending)
        mechanism (get-in config [:sasl :mechanism] "PLAIN")]
    (filterv (fn [cap]
               (and (contains? advertised cap) (not (contains? caps cap)) (not (contains? pending cap))
                    (or (not= cap "sasl")
                        (empty? (get advertised cap))
                        (some #{(message/upper-case mechanism)} (str/split (get advertised cap) #",")))))
             (distinct (concat (when-not (:disable-default-caps? config) default-caps)
                               (:requested-caps config) (when (:sasl config) ["sasl"]))))))

(defn- require-sasl! [client]
  (when (and (get-in client [:config :sasl]) (not (some #{"sasl"} (wanted client))))
    (throw (ex-info "Required SASL mechanism is not advertised" {}))))

(defn- cap-batches [caps]
  (reduce (fn [batches cap]
            (let [batch (conj (peek batches) cap)]
              (if (<= (message/utf8-size (str "CAP REQ :" (str/join " " batch))) 510)
                (conj (pop batches) batch)
                (conj batches [cap])))) [[]] caps))

(defn- request-caps! [client caps]
  (when (seq caps)
    (let [batches (cap-batches caps)]
      (swap! (:state client) update :cap-pending (fnil into []) (mapv set batches))
      (doseq [batch batches] (send-command! client "CAP" "REQ" (str/join " " batch))))))

(defn- cap-name [token] (str/replace token #"^-" ""))

(defn- settle-caps! [client caps]
  (swap! (:state client) update :cap-pending
         (fn [pending] (into [] (keep #(not-empty (reduce disj % caps))) pending))))

(defn- reject-sasl! [client caps]
  (when (and (get-in client [:config :sasl]) (not (:authenticated? @(:state client))) (some #{"sasl"} caps))
    (throw (ex-info "Required SASL capability was rejected or withdrawn" {}))))

(defn- finish-caps! [client]
  (let [{:keys [cap-phase cap-pending authenticated? caps]} @(:state client)]
    (when (and (= :request cap-phase) (empty? cap-pending))
      (if (and (get-in client [:config :sasl]) (not authenticated?))
        (do
          (when-not (contains? caps "sasl")
            (throw (ex-info "Required SASL capability was not acknowledged" {})))
          (let [mechanism (sasl/mechanism (get-in client [:config :sasl]))]
            (swap! (:state client) assoc :sasl mechanism :cap-phase :sasl :sasl-buffer "")
            (send-command! client "AUTHENTICATE" (:name mechanism))))
        (cap-end! client)))))

(defn- handle-cap! [client msg]
  (let [subcommand (message/param msg 1) text (message/trailing msg)]
    (case subcommand
      "LS" (when (= :ls (:cap-phase @(:state client)))
             (swap! (:state client) update :advertised merge (cap-tokens text))
             (when (> (count (:advertised @(:state client))) 128)
               (throw (ex-info "Too many advertised capabilities" {})))
             (when-not (= "*" (message/param msg 2))
               (require-sasl! client)
               (swap! (:state client) assoc :cap-phase :request)
               (request-caps! client (wanted client))
               (finish-caps! client)))
      "ACK" (let [tokens (keys (cap-tokens text))
                  {:keys [advertised caps cap-pending]} @(:state client)
                  pending (into #{} cat cap-pending)]
              (doseq [token tokens]
                (if (str/starts-with? token "-")
                  (swap! (:state client) update :caps disj (subs token 1))
                  (when (and (contains? advertised token) (or (contains? pending token) (contains? caps token)))
                    (swap! (:state client) update :caps conj token))))
              (reject-sasl! client (map cap-name (filter #(str/starts-with? % "-") tokens)))
              (settle-caps! client (map cap-name tokens))
              (finish-caps! client))
      "NAK" (let [caps (map cap-name (keys (cap-tokens text)))]
              (reject-sasl! client caps)
              (settle-caps! client caps)
              (finish-caps! client))
      "NEW" (do
              (swap! (:state client) update :advertised merge (cap-tokens text))
              (when (> (count (:advertised @(:state client))) 128)
                (throw (ex-info "Too many advertised capabilities" {})))
              (request-caps! client (filter (set (keys (cap-tokens text))) (remove #{"sasl"} (wanted client)))))
      "DEL" (let [caps (map cap-name (keys (cap-tokens text)))]
              (doseq [cap caps]
                (swap! (:state client) #(-> % (update :advertised dissoc cap) (update :caps disj cap))))
              (reject-sasl! client caps)
              (settle-caps! client caps)
              (finish-caps! client))
      nil)))

(defn- handle-authenticate! [client msg]
  (let [chunk (message/param msg 0) {:keys [sasl sasl-buffer]} @(:state client)]
    (when-not (and sasl (<= 1 (count chunk) 400))
      (throw (ex-info "Unexpected SASL challenge" {})))
    (let [buffer (str sasl-buffer (when-not (= chunk "+") chunk))]
      (when (> (count buffer) 12000) (throw (ex-info "SASL challenge exceeds limit" {})))
      (swap! (:state client) assoc :sasl-buffer buffer)
      (when (< (count chunk) 400)
        (swap! (:state client) assoc :sasl-buffer "")
        (doseq [response (sasl/chunks (sasl/next! sasl (if (empty? buffer) (byte-array 0) (sasl/decode buffer))))]
          (send-command! client "AUTHENTICATE" response))))))

(defn- dispatch! [client msg]
  (case (:command msg)
    "PING" (apply send-command! client "PONG" (:params msg))
    "CAP" (handle-cap! client msg)
    "AUTHENTICATE" (handle-authenticate! client msg)
    "903" (do
            (let [mechanism (:sasl @(:state client))]
              (when-not (and mechanism (:complete? @(:state mechanism)))
                (throw (ex-info "SASL completed without verified authentication" {}))))
            (swap! (:state client) assoc :authenticated? true :sasl nil :cap-phase :request)
            (finish-caps! client))
    ("902" "904" "905" "906" "907") (throw (ex-info "SASL authentication failed" {:numeric (:command msg)}))
    "433" (when (= :registering (:status @(:state client)))
            (let [base (get-in client [:config :nick])]
              (loop [attempt (inc (:nick-collisions @(:state client)))]
                (when (> attempt 29) (throw (ex-info "Nickname collision limit exceeded" {})))
                (let [suffix (str "_" attempt)
                      nick (str (subs base 0 (min (count base) (- 30 (count suffix)))) suffix)]
                  (if (= nick base)
                    (recur (inc attempt))
                    (do
                      (swap! (:state client) assoc :nick nick :nick-collisions attempt)
                      (send-command! client "NICK" nick)))))))
    "001" (do
            (when (and (get-in client [:config :sasl]) (not (:authenticated? @(:state client))))
              (throw (ex-info "Server registered before required SASL authentication" {})))
            (swap! (:state client) assoc :status :registered :nick (message/param msg 0))
            (.setSoTimeout ^java.net.Socket (:socket (:peer @(:state client)))
                           (int (get-in client [:config :read-timeout-ms] 180000)))
            (deliver (:ready client) client)
            (doseq [channel (get-in client [:config :channels])]
              (send-command! client "JOIN" channel)))
    "NICK" (when (= (message/casefold (or (get-in msg [:prefix :nick]) ""))
                    (message/casefold (:nick @(:state client))))
             (swap! (:state client) assoc :nick (message/param msg 0)))
    "ERROR" (throw (ex-info "IRC server closed the connection" {}))
    nil)
  (when-not (.offer ^ArrayBlockingQueue (:messages client) msg)
    (.poll ^ArrayBlockingQueue (:messages client))
    (.offer ^ArrayBlockingQueue (:messages client) msg)
    (swap! (:state client) update :dropped (fnil inc 0)))
  (doseq [handler (concat (get @(:handlers client) (:command msg)) (get @(:handlers client) "*"))]
    (try (handler client msg)
         (catch Exception e
           (swap! (:state client) assoc :callback-error e)))))

(defn- session! [client]
  (let [config (:config client)
        peer (transport/connect! (assoc config :on-socket
                                        (fn [socket]
                                          (swap! (:state client) assoc :dial-socket socket)
                                          (when @(:stopped? client) (.close ^java.net.Socket socket)))))
        deadline (+ (System/nanoTime) (* 1000000 (:registration-timeout-ms config)))]
    (try
      (.setSoTimeout ^java.net.Socket (:socket peer) (int (:registration-timeout-ms config)))
      (swap! (:state client) assoc :peer peer :status :registering :nick (:nick config)
             :nick-collisions 0 :caps #{} :advertised {} :cap-phase :ls :cap-pending []
             :authenticated? false :sasl nil :sasl-buffer "")
      (when @(:stopped? client) (throw (ex-info "Client stopped" {})))
      (send-command! client "CAP" "LS" "302")
      (when-let [password (:password config)] (send-command! client "PASS" password))
      (send-command! client "NICK" (:nick config))
      (send-command! client "USER" (:user config) "0" "*" (:realname config))
      (loop []
        (when-not (= :registered (:status @(:state client)))
          (when (>= (System/nanoTime) deadline) (throw (ex-info "Registration deadline exceeded" {})))
          (.setSoTimeout ^java.net.Socket (:socket peer) (int (max 1 (quot (- deadline (System/nanoTime)) 1000000)))))
        (if-let [msg (transport/read-message! peer)]
          (do (dispatch! client msg) (recur))
          (when-not @(:stopped? client) (throw (ex-info "IRC connection ended" {})))))
      (finally
        (transport/close-peer! peer)
        (swap! (:state client) dissoc :peer :dial-socket :sasl :sasl-buffer)))))

(defn validate-config
  "Validate before opening a connection, including nested bouncer upstreams."
  [options]
  (let [config (merge {:host "127.0.0.1" :port 6667 :nick "clojure" :user "clojure"
                       :realname "Clojure IRC" :connect-timeout-ms 10000 :registration-timeout-ms 10000
                       :read-timeout-ms 180000 :reconnect-delay-ms 1000 :queue-size 256} options)
        _ (when-not (and (message/valid-nick? (:nick config))
                         (re-matches #"[A-Za-z0-9._-]{1,16}" (:user config))
                         (<= 1 (:port config) 65535)
                         (<= 1 (:queue-size config) 10000)
                         (every? #(<= 1 % Integer/MAX_VALUE)
                                 (map config [:connect-timeout-ms :registration-timeout-ms :read-timeout-ms :reconnect-delay-ms])))
            (throw (ex-info "Invalid client configuration" {})))
        _ (when (and (or (:password config) (:sasl config))
                     (not (or (:tls? config) (:allow-insecure-auth? config))))
            (throw (ex-info "Credentials require TLS or explicit :allow-insecure-auth?" {})))
        _ (when (and (= "EXTERNAL" (some-> (get-in config [:sasl :mechanism]) message/upper-case)) (not (:tls? config)))
            (throw (ex-info "SASL EXTERNAL requires TLS" {})))
        _ (doseq [channel (:channels config)]
            (when-not (message/valid-channel? channel) (throw (ex-info "Invalid channel" {}))))
        _ (message/format (message/message "USER" (:user config) "0" "*" (:realname config)))
        _ (when-not (and (<= (count (:requested-caps config)) 64)
                         (<= (message/utf8-size (str/join " " (:requested-caps config))) 350)
                         (every? #(and (string? %) (re-matches #"[A-Za-z0-9./-]{1,64}" %)) (:requested-caps config)))
            (throw (ex-info "Invalid requested capabilities" {})))
        _ (when (:sasl config) (sasl/mechanism (:sasl config)))]
    (when (:password config) (message/format (message/message "PASS" (:password config))))
    config))

(defn start!
  "Starts an asynchronous client. Reconnect creates fresh CAP and SASL state."
  [options]
  (let [config (validate-config options)
        client {:config config :state (atom {:status :connecting :nick (:nick config) :caps #{} :dropped 0})
                :messages (ArrayBlockingQueue. (int (:queue-size config)))
                :handlers (atom (if-let [f (:on-message config)] {"*" [f]} {}))
                :ready (promise) :done (promise) :stopped? (atom false) :thread (atom nil)}]
    (reset! (:thread client)
            (transport/thread! "irc-client"
                               (fn []
                                 (try
                                   (loop []
                                     (when-not @(:stopped? client)
                                       (try (session! client)
                                            (catch Exception e
                                              (swap! (:state client) assoc :last-error e :status :disconnected)
                                              (deliver (:ready client) e)))
                                       (when (and (:auto-reconnect? config) (not @(:stopped? client)))
                                         (Thread/sleep (long (:reconnect-delay-ms config)))
                                         (recur))))
                                   (catch InterruptedException _)
                                   (finally
                                     (when-let [socket (:dial-socket @(:state client))] (.close ^java.net.Socket socket))
                                     (reset! (:stopped? client) true)
                                     (swap! (:state client) assoc :status :stopped)
                                     (deliver (:ready client) (ex-info "Client stopped before registration" {}))
                                     (deliver (:done client) :stopped))))))
    client))

(defn await-ready!
  ([client] (await-ready! client 10000))
  ([client timeout-ms]
   (let [result (deref (:ready client) timeout-ms ::timeout)]
     (cond (= result ::timeout) (throw (ex-info "IRC registration timed out" {}))
           (instance? Throwable result) (throw result)
           :else result))))

(defn close! [client]
  (reset! (:stopped? client) true)
  (when-let [socket (:dial-socket @(:state client))] (.close ^java.net.Socket socket))
  (when-let [peer (:peer @(:state client))] (transport/close-peer! peer))
  (when-let [^Thread thread @(:thread client)] (.interrupt thread))
  (deref (:done client) 5000 :timeout))
