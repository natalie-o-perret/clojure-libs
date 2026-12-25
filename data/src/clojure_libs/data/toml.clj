(ns clojure-libs.data.toml
  (:refer-clojure :exclude [format])
  (:require [clojure-libs.data :as data]
            [clojure-libs.data.internal :as internal])
  (:import [com.electronwill.nightconfig.core CommentedConfig UnmodifiableConfig]
           [com.electronwill.nightconfig.toml TomlFormat TomlParser TomlWriter]
           [java.io StringReader StringWriter]
           [java.util ArrayList LinkedHashMap]
           [java.util.function Predicate]))

(def eof internal/eof)

(defn- from-config [value]
  (cond
    (instance? UnmodifiableConfig value)
    (into {} (map (fn [[k v]] [k (from-config v)])) (.valueMap ^UnmodifiableConfig value))
    (instance? java.util.List value) (mapv from-config value)
    :else value))

(defn unmarshal "Decode TOML, retaining java.time date and time values." [input]
  (from-config (.parse (TomlParser.) (StringReader. (internal/text input)))))

(defn- to-config [value]
  (cond
    (map? value)
    (let [out (LinkedHashMap.)]
      (doseq [key (data/sorted-keys value)]
        (let [name (internal/key-string key)]
          (when (.containsKey out name)
            (throw (ex-info "Object keys have the same encoded name" {:key name})))
          (.put out name (to-config (get value key)))))
      (CommentedConfig/wrap out (TomlFormat/instance)))
    (vector? value) (ArrayList. ^java.util.Collection (mapv to-config value))
    :else (internal/to-java value)))

(defn marshal "Encode deterministic TOML. The root must be a map." [value]
  (when-not (map? value) (throw (ex-info "TOML root must be a map" {})))
  (let [out (StringWriter.)
        writer (doto (TomlWriter.)
                 (.setIndent "  ") (.setNewline "\n")
                 (.setWriteTableInlinePredicate (reify Predicate (test [_ _] false)))
                 (.setIndentArrayElementsPredicate (reify Predicate (test [_ _] false))))]
    (.write writer (to-config value) out)
    (let [encoded (str out)]
      (if (.endsWith encoded "\n") encoded (str encoded "\n")))))

(defn format "Re-encode a TOML document, dropping comments and lexical choices." [input]
  (marshal (unmarshal input)))

(defn valid? [input] (internal/valid? unmarshal input))

(defn new-decoder "Return a decoder for one complete TOML document." [input]
  (internal/document-decoder [(unmarshal input)]))

(defn new-encoder "Return a function that writes one TOML document." [output]
  (fn [value] (internal/write-text! output (marshal value))))
