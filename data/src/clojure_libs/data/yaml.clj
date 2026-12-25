(ns clojure-libs.data.yaml
  (:refer-clojure :exclude [format])
  (:require [clojure.string :as str]
            [clojure-libs.data.internal :as internal])
  (:import [java.io StringReader]
           [org.yaml.snakeyaml DumperOptions DumperOptions$FlowStyle DumperOptions$LineBreak LoaderOptions Yaml]
           [org.yaml.snakeyaml.constructor SafeConstructor]
           [org.yaml.snakeyaml.events AliasEvent]
           [org.yaml.snakeyaml.representer Representer]))

(def eof internal/eof)

(defn- codec []
  (let [loading (doto (LoaderOptions.)
                  (.setAllowDuplicateKeys false) (.setAllowRecursiveKeys false)
                  (.setMaxAliasesForCollections 0) (.setNestingDepthLimit 50)
                  (.setCodePointLimit internal/max-input-chars))
        dumping (doto (DumperOptions.)
                  (.setIndent 2) (.setIndicatorIndent 0) (.setSplitLines false)
                  (.setDefaultFlowStyle DumperOptions$FlowStyle/BLOCK)
                  (.setLineBreak DumperOptions$LineBreak/UNIX))]
    (Yaml. (SafeConstructor. loading) (Representer. dumping) dumping loading)))

(defn documents
  "Decode the complete safe YAML stream. Aliases, duplicate keys and custom tags fail."
  [input]
  (let [text (internal/text input)
        yaml (codec)]
    (doseq [event (.parse yaml (StringReader. text))]
      (when (instance? AliasEvent event)
        (throw (ex-info "YAML aliases are not allowed" {}))))
    (let [docs (mapv internal/from-java (.loadAll yaml text))]
      (when (empty? docs) (throw (ex-info "YAML input contains no documents" {})))
      docs)))

(defn unmarshal
  "Decode exactly one safe YAML document. Use documents for streams."
  [input]
  (let [docs (documents input)]
    (when-not (= 1 (count docs)) (throw (ex-info "Expected one YAML document" {})))
    (first docs)))

(defn marshal "Encode deterministic two-space YAML." [value]
  (.dump (codec) (internal/to-java value)))

(defn format
  "Re-encode every document. Formatting is value-based, not comment-preserving."
  [input]
  (str/join "---\n" (map marshal (documents input))))

(defn valid? [input] (internal/valid? documents input))

(defn new-decoder "Return a buffered document decoder. The whole stream is validated first." [input]
  (internal/document-decoder (documents input)))

(defn new-encoder "Return a function that writes YAML documents separated by markers." [output]
  (let [written? (atom false)]
    (fn [value]
      (let [encoded (marshal value)]
        (internal/write-text! output (str (when @written? "---\n") encoded))
        (reset! written? true)
        nil))))
