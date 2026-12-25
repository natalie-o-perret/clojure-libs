(ns clojure-libs.protocols.irc.server
  (:require [clojure-libs.protocols.irc.router :as router]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server.capabilities :as capabilities]
            [clojure-libs.protocols.irc.server.configuration :as configuration]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.net Socket]
           [java.time Instant]
           [javax.net.ssl ExtendedSSLSession SNIHostName SSLSocket]))

(def validate-accounts configuration/validate-accounts)
(def validate-options configuration/validate-options)

(defn- apply-result! [runtime result]
  (let [result (capabilities/finish-result @(:state runtime) nil {} result)]
    (reset! (:state runtime) (:state result))
    (let [failed (reduce (fn [failed [id msg]]
                           (if-let [peer (get @(:connections runtime) id)]
                             (if (try (transport/enqueue! peer msg) (catch Exception _ false)) failed (conj failed peer))
                             failed)) #{} (:send result))]
      (doseq [id (:close result) :let [peer (get @(:connections runtime) id)] :when peer]
        (transport/drain-close! peer 1000))
      failed)))

(defn- server-name [^Socket socket]
  (when (instance? SSLSocket socket)
    (let [session (.getSession ^SSLSocket socket)]
      (when (instance? ExtendedSSLSession session)
        (some #(when (instance? SNIHostName %) (.getAsciiName ^SNIHostName %))
              (.getRequestedServerNames ^ExtendedSSLSession session))))))

(defn start!
  "Start an IRC server, bound to loopback unless :bind is supplied. TLS needs :ssl-context."
  [options]
  (let [options (validate-options options)
        dummy (fn [credentials]
                (when-let [hash (:password-hash (first (vals credentials)))]
                  (sasl/password-hash (str (java.util.UUID/randomUUID)) (Long/parseLong (subs hash 4 6)))))
        now (Instant/now)
        runtime {:state (atom (router/initial-state (assoc options :now now :started-at now
                                                           :dummy-password-hash (dummy (:accounts options)) :dummy-oper-hash (dummy (:opers options)))))
                 :connections (atom {}) :lock (Object.) :errors (atom [])}
        handle (fn [peer]
                 (let [id (:id peer) deadline (+ (System/nanoTime) (* 1000000 (:registration-timeout-ms options)))]
                   (try
                     (locking (:lock runtime)
                       (when (>= (count @(:connections runtime)) (:max-clients options))
                         (throw (ex-info "Server client limit reached" {})))
                       (swap! (:connections runtime) assoc id peer)
                       (swap! (:state runtime) #(router/add-client (assoc % :now (Instant/now)) id
                                                                   {:tls? (:tls? peer) :server-name (server-name (:socket peer))
                                                                    :host (.getHostAddress (.getInetAddress ^Socket (:socket peer)))})))
                     (loop []
                       (let [registered? (get-in @(:state runtime) [:clients id :registered?])
                             timeout (if registered? (:read-timeout-ms options)
                                         (max 1 (quot (- deadline (System/nanoTime)) 1000000)))]
                         (when (and (not registered?) (>= (System/nanoTime) deadline))
                           (throw (ex-info "Registration deadline exceeded" {})))
                         (.setSoTimeout ^Socket (:socket peer) (int timeout))
                         (when-let [msg (transport/read-message! peer)]
                           (let [failed (locking (:lock runtime)
                                          (apply-result! runtime (router/route (assoc @(:state runtime) :now (Instant/now)) id msg)))]
                             (doseq [peer failed] (transport/close-peer! peer)))
                           (when-not (or @(:closed? peer) @(:draining? peer)) (recur)))))
                     (catch Exception e
                       (transport/close-peer! peer)
                       (swap! (:errors runtime) #(vec (take-last 16 (conj % {:type (class e) :reason (.getMessage e)})))))
                     (finally
                       (when-not @(:draining? peer) (transport/close-peer! peer))
                       (let [failed (locking (:lock runtime)
                                      (swap! (:connections runtime) dissoc id)
                                      (apply-result! runtime (router/disconnect (assoc @(:state runtime) :now (Instant/now)) id "Connection closed")))]
                         (doseq [peer failed] (transport/close-peer! peer)))))))
        listener (transport/listen! (if (contains? options :tls-port) (dissoc options :ssl-context) options) handle)
        tls-listener (try
                       (when (contains? options :tls-port)
                         (transport/listen! (assoc options :bind (:tls-bind options (:bind options)) :port (:tls-port options)) handle))
                       (catch Exception e (transport/stop! listener) (throw e)))]
    (merge listener runtime {:tls-listener tls-listener :tls-port (if tls-listener (:port tls-listener)
                                                                      (when (:ssl-context options) (:port listener)))})))

(defn stop! [server]
  (doseq [listener (remove nil? [server (:tls-listener server)])]
    (transport/stop! listener)
    (when-not (transport/wait-empty! listener 5000) (throw (ex-info "Server sessions did not stop" {}))))
  :stopped)
