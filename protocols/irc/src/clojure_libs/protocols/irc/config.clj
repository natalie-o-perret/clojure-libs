(ns clojure-libs.protocols.irc.config
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.io PushbackReader StringReader]
           [org.tomlj Toml TomlArray TomlTable]))

(defn- from-toml [value]
  (cond
    (instance? TomlTable value)
    (into {} (for [entry (.entrySet ^TomlTable value)]
               [(keyword (.getKey ^java.util.Map$Entry entry))
                (from-toml (.getValue ^java.util.Map$Entry entry))]))
    (instance? TomlArray value) (mapv #(from-toml (.get ^TomlArray value %)) (range (.size ^TomlArray value)))
    :else value))

(defn parse [text type]
  (case type
    :toml (let [parsed (Toml/parse ^String text)]
            (when (.hasErrors parsed) (throw (ex-info "Invalid TOML configuration" {:errors (mapv str (.errors parsed))})))
            (from-toml parsed))
    :edn (with-open [reader (PushbackReader. (StringReader. text))]
           (let [options {:eof ::eof :readers {} :default (fn [_ _] (throw (ex-info "Tagged configuration values are unsupported" {})))}
                 value (edn/read options reader)]
             (when (or (= value ::eof) (not= ::eof (edn/read options reader)))
               (throw (ex-info "Expected one EDN configuration map" {})))
             value))
    (throw (ex-info "Expected .edn or .toml configuration" {}))))

(def common-fields #{:bind :port :name :tls :max-clients :read-timeout-ms :registration-timeout-ms
                     :handshake-timeout-ms :queue-size :allow-insecure-auth? :allow-insecure-auth :need-client-auth? :need-client-auth})
(def server-fields (into common-fields #{:network :motd :accounts :password-hash :require-auth? :require-auth
                                         :history-limit :max-channels :max-channels-per-user :opers :sts :tls-port :tls-bind}))
(def bouncer-fields (into common-fields #{:users :history-limit :replay-limit :max-channels-per-network}))
(def client-fields #{:host :port :nick :user :realname :password :tls? :tls-enabled :tls :sasl :channels
                     :requested-caps :disable-default-caps? :disable-default-caps :allow-insecure-auth? :allow-insecure-auth
                     :connect-timeout-ms :registration-timeout-ms :read-timeout-ms :reconnect-delay-ms :auto-reconnect?
                     :auto-reconnect :queue-size})

(defn- reject-unknown! [value fields]
  (when-not (map? value) (throw (ex-info "Configuration section must be a map" {})))
  (when-let [unknown (seq (remove fields (keys value)))]
    (throw (ex-info "Unknown or unported configuration fields" {:fields (vec unknown)}))))

(defn- flags [value]
  (reduce (fn [m key]
            (if (contains? m key) (-> m (assoc (keyword (str (name key) "?")) (get m key)) (dissoc key)) m))
          value [:allow-insecure-auth :require-auth :need-client-auth :disable-default-caps :auto-reconnect :auto-connect :preload]))

(defn- names-to-strings [m]
  (when m (into {} (map (fn [[key value]] [(if (keyword? key) (name key) key) value]) m))))

(defn- fields [m]
  (when-not (map? m) (throw (ex-info "Expected configuration map" {})))
  (into {} (map (fn [[key value]] [(keyword (str/replace (name key) "_" "-")) value]) m)))

(defn- tls [value]
  (if-let [tls-options (some-> (:tls value) fields)]
    (do (reject-unknown! tls-options #{:key-store :key-password :trust-store :trust-password})
        (-> value (dissoc :tls) (assoc :ssl-context (transport/tls-context tls-options)))) value))

(defn- client-config
  ([value] (client-config value false))
  ([value network?]
   (let [value (fields value)]
     (reject-unknown! value (if network? (into client-fields #{:auto-connect? :auto-connect}) client-fields))
     (let [value (flags value) value (cond-> value (:tls-enabled value) (assoc :tls? true))]
       (cond-> (dissoc (tls value) :tls-enabled) (:tls value) (assoc :tls? true))))))

(defn- user-config [user]
  (let [user (fields user)]
    (reject-unknown! user #{:password-hash :networks})
    (update user :networks #(into {} (for [[network options] (names-to-strings %)]
                                       [network (client-config options true)])))))

(defn prepare
  "Validates supported fields. Go-only options fail explicitly instead of being silently ignored."
  [value]
  (reject-unknown! value #{:server :bouncer :client :xdcc})
  (when (empty? value) (throw (ex-info "Empty IRC configuration" {})))
  (into {}
        (for [[section options] value :let [options (fields options)]]
          [section
           (case section
             :server
             (do (reject-unknown! options server-fields)
                 (-> (flags options)
                     (update :accounts #(into {} (for [[name account] (names-to-strings %)] [name (fields account)])))
                     (update :opers #(into {} (for [[name oper] (names-to-strings %)] [name (fields oper)])))
                     (cond-> (:sts options) (update :sts #(flags (fields %))))
                     tls
                     server/validate-options))
             :client (client-config options)
             :bouncer
             (do (reject-unknown! options bouncer-fields)
                 (-> (flags options) tls
                     (update :users #(server/validate-accounts
                                      (into {} (for [[name user] (names-to-strings %)] [name (user-config user)]))))))
             :xdcc
             (do (reject-unknown! options #{:bot :pack :dest :channel :list? :list :timeout-ms :allow-private-dcc? :allow-private-dcc
                                            :offset :max-bytes :bind :port :advertise-address})
                 (cond-> options
                   (contains? options :list) (-> (assoc :list? (:list options)) (dissoc :list))
                   (contains? options :allow-private-dcc) (-> (assoc :allow-private-dcc? (:allow-private-dcc options)) (dissoc :allow-private-dcc)))))])))

(defn load-config [path]
  (let [file (io/file path)]
    (when (> (.length file) 1048576) (throw (ex-info "IRC configuration exceeds 1 MiB" {})))
    (prepare (parse (slurp file :encoding "UTF-8")
                    (cond (str/ends-with? (str path) ".toml") :toml
                          (str/ends-with? (str path) ".edn") :edn
                          :else :unknown)))))
