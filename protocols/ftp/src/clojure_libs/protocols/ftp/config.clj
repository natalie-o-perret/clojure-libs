(ns clojure-libs.protocols.ftp.config
  "TOML configuration, parsed by tomlj with unknown fields rejected."
  (:refer-clojure :exclude [load-file])
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io Reader StringReader]
           [org.tomlj Toml TomlArray TomlTable]))

(def defaults {:host "127.0.0.1" :port 2121 :name "clojure-ftp"})

(declare table)

(defn- value [x]
  (cond
    (instance? TomlTable x) (table x)
    (instance? TomlArray x) (mapv #(value (.get ^TomlArray x (int %))) (range (.size ^TomlArray x)))
    :else x))

(defn- table [^TomlTable t]
  (into {} (map (fn [key] [(keyword (str/replace key "_" "-")) (value (.get t ^String key))]) (.keySet t))))

(defn- known! [m allowed]
  (when-not (map? m) (throw (ex-info "Expected a TOML table" {})))
  (when-let [unknown (seq (remove allowed (keys m)))]
    (throw (ex-info "Unknown FTP configuration fields" {:fields (vec unknown)}))))

(defn parse
  "Parse a TOML string or Reader into server/start! options. Does not close the Reader."
  [input]
  (let [parsed (Toml/parse ^Reader (if (string? input) (StringReader. input) input))]
    (when (.hasErrors parsed)
      (throw (ex-info "Invalid FTP TOML configuration" {:errors (mapv str (.errors parsed))})))
    (let [{:keys [server root users tls] :as config} (table parsed)
          server (or server {})]
      (known! config #{:server :root :users :tls})
      (known! server #{:name :listen :host :port :banner :welcome-message :passive-port-start
                       :passive-port-end :max-connections :idle-timeout-seconds :active :shutdown-timeout-ms})
      (when (and (contains? server :active) (not (boolean? (:active server))))
        (throw (ex-info "Server active must be a boolean" {})))
      (when (contains? server :shutdown-timeout-ms)
        (let [timeout (:shutdown-timeout-ms server)]
          (when-not (and (integer? timeout) (<= 0 timeout Integer/MAX_VALUE))
            (throw (ex-info "Invalid shutdown timeout" {})))))
      (when-not (or (nil? users) (vector? users)) (throw (ex-info "Users must be an array of tables" {})))
      (doseq [user users]
        (known! user #{:name :password :home :write :write?})
        (when-not (or (nil? (:write user)) (boolean? (:write user)))
          (throw (ex-info "User write must be a boolean" {}))))
      (when tls
        (known! tls #{:mode :keystore :password :type})
        (when-not (#{"explicit" "implicit"} (get tls :mode "explicit"))
          (throw (ex-info "TLS mode must be explicit or implicit" {}))))
      (merge (if (:listen server) (dissoc defaults :host :port) defaults)
             (cond-> (dissoc server :active) (contains? server :active) (assoc :active? (:active server)))
             {:root root :users (mapv #(-> % (assoc :write? (or (:write %) (:write? %) false)) (dissoc :write)) users)}
             (when tls {:tls (update tls :mode #(keyword (or % "explicit")))})))))

(defn load-file [path]
  (with-open [reader (io/reader path)] (parse reader)))
