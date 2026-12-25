(ns clojure-libs.protocols.irc.server
  (:require [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.router :as router]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net Socket]
           [java.time Instant]))

(defn validate-accounts [accounts]
  (let [canonical (into {} (map (fn [[name value]] [(message/lower-case name) value]) accounts))
        costs (set (map #(when (sasl/valid-hash? (:password-hash %)) (subs (:password-hash %) 4 6)) (vals accounts)))]
    (when-not (and (= (count canonical) (count accounts))
                   (every? #(re-matches #"[A-Za-z0-9._-]{1,64}" %) (keys accounts))
                   (every? #(sasl/valid-hash? (:password-hash %)) (vals accounts))
                   (<= (count costs) 1))
      (throw (ex-info "Accounts require unique names and bcrypt hashes with the same cost" {})))
    canonical))

(defn- apply-result! [runtime result]
  (reset! (:state runtime) (:state result))
  (doseq [[id msg] (:send result) :let [peer (get @(:connections runtime) id)] :when peer]
    (try (transport/send! peer (router/render msg (get-in result [:state :clients id :caps] #{})))
         (catch Exception _ (transport/close-peer! peer))))
  (doseq [id (:close result) :let [peer (get @(:connections runtime) id)] :when peer]
    (transport/close-peer! peer)))

(defn start!
  "Start an IRC server, bound to loopback unless :bind is supplied. TLS needs :ssl-context."
  [options]
  (doseq [[_ account] (:accounts options)]
    (when-not (= #{:password-hash} (set (keys account)))
      (throw (ex-info "Only password-hash is supported for server accounts" {}))))
  (let [options (merge {:name "irc.local" :network "ClojureNet" :registration-timeout-ms 10000
                        :read-timeout-ms 180000 :history-limit 500 :max-clients 128} options)
        _ (when-not (and (re-matches #"[A-Za-z0-9.-]{1,64}" (:name options))
                         (<= 1 (:max-channels options 1024) 100000)
                         (<= 1 (:max-channels-per-user options 32) 1000)
                         (<= 1 (:history-limit options) 10000)
                         (<= 1 (:max-clients options) 10000)
                         (pos? (:registration-timeout-ms options)))
            (throw (ex-info "Invalid server limits or name" {})))
        accounts (validate-accounts (:accounts options))
        _ (when (and (:password-hash options) (not (sasl/valid-hash? (:password-hash options))))
            (throw (ex-info "Server password must be a bcrypt hash" {})))
        _ (when (and (:require-auth? options) (empty? accounts))
            (throw (ex-info "Required authentication needs accounts" {})))
        _ (when (and (or (:password-hash options) (seq accounts))
                     (not (or (:ssl-context options) (:allow-insecure-auth? options))))
            (throw (ex-info "Server credentials require TLS or explicit :allow-insecure-auth?" {})))
        dummy (when-let [hash (:password-hash (first (vals accounts)))]
                (sasl/password-hash (str (java.util.UUID/randomUUID)) (Long/parseLong (subs hash 4 6))))
        runtime {:state (atom (router/initial-state (assoc options :accounts accounts :dummy-password-hash dummy)))
                 :connections (atom {}) :lock (Object.) :errors (atom [])}
        listener (transport/listen!
                  options
                  (fn [peer]
                    (let [id (:id peer) deadline (+ (System/nanoTime) (* 1000000 (:registration-timeout-ms options)))]
                      (try
                        (locking (:lock runtime)
                          (swap! (:connections runtime) assoc id peer)
                          (swap! (:state runtime) router/add-client id
                                 {:tls? (:tls? peer) :host (.getHostAddress (.getInetAddress ^Socket (:socket peer)))}))
                        (loop []
                          (let [registered? (get-in @(:state runtime) [:clients id :registered?])
                                timeout (if registered? (:read-timeout-ms options)
                                            (max 1 (quot (- deadline (System/nanoTime)) 1000000)))]
                            (when (and (not registered?) (>= (System/nanoTime) deadline))
                              (throw (ex-info "Registration deadline exceeded" {})))
                            (.setSoTimeout ^Socket (:socket peer) (int timeout))
                            (when-let [msg (transport/read-message! peer)]
                              (locking (:lock runtime)
                                (apply-result! runtime (router/route (assoc @(:state runtime) :now (Instant/now)) id msg)))
                              (when-not @(:closed? peer) (recur)))))
                        (catch Exception e
                          (swap! (:errors runtime) #(vec (take-last 16 (conj % {:type (class e) :reason (.getMessage e)})))))
                        (finally
                          (transport/close-peer! peer)
                          (locking (:lock runtime)
                            (swap! (:connections runtime) dissoc id)
                            (apply-result! runtime (router/disconnect @(:state runtime) id "Connection closed"))))))))]
    (merge listener runtime)))

(defn stop! [server]
  (transport/stop! server)
  (when-not (transport/wait-empty! server 5000) (throw (ex-info "Server sessions did not stop" {})))
  :stopped)
