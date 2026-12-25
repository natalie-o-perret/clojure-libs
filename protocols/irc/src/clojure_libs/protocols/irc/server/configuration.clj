(ns clojure-libs.protocols.irc.server.configuration
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl])
  (:import [javax.net.ssl SSLContext]))

(defn validate-accounts [accounts]
  (when-not (or (nil? accounts) (map? accounts)) (throw (ex-info "Expected a named credential map" {})))
  (when-not (every? #(and (string? %) (re-matches #"[A-Za-z0-9._-]{1,64}" %)) (keys accounts))
    (throw (ex-info "Invalid credential name" {})))
  (let [canonical (into {} (map (fn [[name value]] [(message/lower-case name) value]) accounts))
        costs (set (map #(when (sasl/valid-hash? (:password-hash %)) (subs (:password-hash %) 4 6)) (vals accounts)))]
    (when-not (and (= (count canonical) (count accounts))
                   (every? #(sasl/valid-hash? (:password-hash %)) (vals accounts)) (<= (count costs) 1))
      (throw (ex-info "Accounts require unique names and bcrypt hashes with the same cost" {})))
    canonical))

(defn- known-fields! [value allowed]
  (when-not (and (map? value) (every? allowed (keys value)))
    (throw (ex-info "Unknown or invalid server configuration field" {}))))

(defn- host? [value]
  (and (string? value) (<= 1 (count value) 253) (boolean (re-matches #"[A-Za-z0-9._-]+" value))))

(defn- server-accounts [accounts]
  (let [accounts (validate-accounts accounts)
        accounts (into {} (for [[key account] accounts :let [name (:name account key)]]
                            (do (known-fields! account #{:name :password-hash :host})
                                (when-not (and (string? name) (re-matches #"[A-Za-z0-9._-]{1,64}" name)
                                               (or (nil? (:host account)) (host? (:host account))))
                                  (throw (ex-info "Invalid account display name or vhost" {})))
                                [key (assoc account :name name)])))]
    (when-not (= (count accounts) (count (set (map #(message/lower-case (:name %)) (vals accounts)))))
      (throw (ex-info "Account display names must be distinct" {})))
    accounts))

(def allowed-fields
  #{:name :network :motd :bind :port :ssl-context :tls-port :tls-bind :max-clients :queue-size
    :read-timeout-ms :registration-timeout-ms :handshake-timeout-ms :need-client-auth?
    :accounts :opers :password-hash :require-auth? :allow-insecure-auth?
    :history-limit :max-channels :max-channels-per-user :sts})

(defn validate-options [options]
  (known-fields! options allowed-fields)
  (let [options (merge {:name "irc.local" :network "ClojureNet" :motd "Welcome to ClojureNet" :bind "127.0.0.1" :port 0
                        :registration-timeout-ms 10000 :read-timeout-ms 180000 :handshake-timeout-ms 10000
                        :history-limit 500 :max-clients 128 :queue-size 256 :max-channels 1024 :max-channels-per-user 32} options)
        accounts (server-accounts (:accounts options)) opers (validate-accounts (:opers options))
        _ (doseq [[_ oper] opers] (known-fields! oper #{:password-hash}))
        _ (doseq [flag [:need-client-auth? :require-auth? :allow-insecure-auth?] :when (contains? options flag)]
            (when-not (boolean? (get options flag)) (throw (ex-info "Server flags must be booleans" {:field flag}))))
        _ (doseq [field [:bind :tls-bind] :when (contains? options field)]
            (when-not (and (string? (get options field)) (re-matches #"[^\x00-\x20]{1,253}" (get options field)))
              (throw (ex-info "Invalid listener bind address" {:field field}))))
        _ (doseq [[field maximum] [[:port 65535] [:tls-port 65535] [:max-clients 10000] [:queue-size 10000]
                                   [:history-limit 10000] [:max-channels 100000] [:max-channels-per-user 1000]
                                   [:read-timeout-ms Integer/MAX_VALUE] [:registration-timeout-ms Integer/MAX_VALUE]
                                   [:handshake-timeout-ms Integer/MAX_VALUE]]
                  :when (contains? options field)]
            (when-not (and (integer? (get options field)) (<= (if (#{:port :tls-port} field) 0 1) (get options field) maximum))
              (throw (ex-info "Invalid server limit" {:field field}))))
        _ (when-not (and (string? (:name options)) (re-matches #"[A-Za-z0-9.-]{1,64}" (:name options))
                         (string? (:network options)) (re-matches #"[A-Za-z0-9._-]{1,64}" (:network options))
                         (string? (:motd options)) (<= (count (str/split-lines (:motd options))) 100)
                         (every? #(and (<= (message/utf8-size %) 350) (not (re-find #"[\x00\r]" %))) (str/split-lines (:motd options))))
            (throw (ex-info "Invalid server name, network or MOTD" {})))
        _ (when (and (:ssl-context options) (not (instance? SSLContext (:ssl-context options))))
            (throw (ex-info "Expected a JDK SSLContext" {})))
        _ (when (and (contains? options :tls-port) (nil? (:ssl-context options)))
            (throw (ex-info "tls-port requires an SSLContext" {})))
        _ (when (and (:password-hash options) (not (sasl/valid-hash? (:password-hash options))))
            (throw (ex-info "Server password must be a bcrypt hash" {})))
        _ (when (and (:require-auth? options) (empty? accounts))
            (throw (ex-info "Required authentication needs accounts" {})))
        _ (when (and (or (:password-hash options) (seq accounts) (seq opers))
                     (not (or (:ssl-context options) (:allow-insecure-auth? options))))
            (throw (ex-info "Server credentials require TLS or explicit :allow-insecure-auth?" {})))
        sts (:sts options)]
    (when sts
      (known-fields! sts #{:port :duration-seconds :preload? :hostnames})
      (when-not (and (:ssl-context options) (integer? (:port sts)) (<= 1 (:port sts) 65535)
                     (integer? (:duration-seconds sts)) (<= 0 (:duration-seconds sts) 9223372036)
                     (or (nil? (:preload? sts)) (boolean? (:preload? sts)))
                     (or (not (:preload? sts)) (pos? (:duration-seconds sts)))
                     (sequential? (:hostnames sts)) (<= 1 (count (:hostnames sts)) 32)
                     (every? host? (:hostnames sts)))
        (throw (ex-info "STS requires valid TLS, hostnames, port and duration-seconds" {}))))
    (assoc options :accounts accounts :opers opers)))
