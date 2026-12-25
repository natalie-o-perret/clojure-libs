(ns clojure-libs.data.xml
  (:refer-clojure :exclude [format])
  (:require [clojure.string :as str]
            [clojure-libs.data.internal :as internal])
  (:import [java.io StringReader]
           [javax.xml XMLConstants]
           [javax.xml.parsers DocumentBuilderFactory]
           [org.w3c.dom Document Node]
           [org.xml.sax ErrorHandler InputSource]))

(def eof internal/eof)

(defn- parser []
  (let [factory (doto (DocumentBuilderFactory/newInstance)
                  (.setNamespaceAware true) (.setXIncludeAware false) (.setExpandEntityReferences false)
                  (.setFeature XMLConstants/FEATURE_SECURE_PROCESSING true)
                  (.setFeature "http://apache.org/xml/features/disallow-doctype-decl" true)
                  (.setFeature "http://xml.org/sax/features/external-general-entities" false)
                  (.setFeature "http://xml.org/sax/features/external-parameter-entities" false)
                  (.setFeature "http://apache.org/xml/features/nonvalidating/load-external-dtd" false)
                  (.setAttribute XMLConstants/ACCESS_EXTERNAL_DTD "")
                  (.setAttribute XMLConstants/ACCESS_EXTERNAL_SCHEMA "")
                  (.setAttribute "http://www.oracle.com/xml/jaxp/properties/maxElementDepth" "100")
                  (.setAttribute "http://www.oracle.com/xml/jaxp/properties/elementAttributeLimit" "1000"))]
    (doto (.newDocumentBuilder factory)
      (.setErrorHandler (reify ErrorHandler
                          (warning [_ _])
                          (error [_ error] (throw error))
                          (fatalError [_ error] (throw error)))))))

(defn- children [^Node node]
  (let [nodes (.getChildNodes node)]
    (map #(.item nodes %) (range (.getLength nodes)))))

(declare from-node)

(defn- from-node [^Node node]
  (case (.getNodeType node)
    1 {:tag (.getNodeName node)
       :attrs (let [attrs (.getAttributes node)]
                (into (sorted-map)
                      (for [i (range (.getLength attrs))
                            :let [attribute (.item attrs i)]]
                        [(.getNodeName attribute) (.getNodeValue attribute)])))
       :content (mapv from-node (children node))}
    3 (.getNodeValue node)
    4 {:cdata (.getNodeValue node)}
    7 {:pi [(.getNodeName node) (.getNodeValue node)]}
    8 {:comment (.getNodeValue node)}
    (throw (ex-info "Unsupported XML node" {:type (.getNodeType node)}))))

(defn unmarshal
  "Decode one XML document as {:type :document :declaration? bool :content [...]}.
  Elements are {:tag string :attrs map :content vector}. Text order is retained."
  [input]
  (let [text (internal/text input)
        ^Document doc (.parse (parser) (InputSource. (StringReader. text)))]
    {:type :document
     :declaration? (str/starts-with? text "<?xml")
     :content (mapv from-node (children doc))}))

(defn- escape-text [value]
  (str/escape value {\& "&amp;" \< "&lt;" \> "&gt;" \return "&#13;"}))

(defn- escape-attribute [value]
  (str/escape value {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;"
                     \newline "&#10;" \return "&#13;" \tab "&#9;"}))

(defn- validate-name! [^Document document name]
  (when-not (string? name)
    (throw (ex-info "Invalid XML qualified name" {:name name})))
  (let [parts (str/split name #":" -1)]
    (when-not (and (<= (count parts) 2) (every? seq parts))
      (throw (ex-info "Invalid XML qualified name" {:name name})))
    (doseq [part parts] (.createElement document part))))

(defn- validate-node! [^Document document node]
  (cond
    (string? node) nil
    (contains? node :comment)
    (when-not (and (string? (:comment node)) (not (str/includes? (:comment node) "--"))
                   (not (str/ends-with? (:comment node) "-")))
      (throw (ex-info "Invalid XML comment delimiter" {})))
    (contains? node :cdata)
    (when-not (and (string? (:cdata node)) (not (str/includes? (:cdata node) "]]>")))
      (throw (ex-info "Invalid XML CDATA delimiter" {})))
    (contains? node :pi)
    (let [[target value :as pi] (:pi node)]
      (when-not (and (= 2 (count pi)) (string? target) (string? value)
                     (not= "xml" (str/lower-case target)) (not (str/includes? value "?>")))
        (throw (ex-info "Invalid XML processing instruction" {})))
      (.createProcessingInstruction document target value))
    (:tag node)
    (do (validate-name! document (:tag node))
        (doseq [name (keys (:attrs node))] (validate-name! document name))
        (doseq [child (:content node)] (validate-node! document child)))
    :else (throw (ex-info "Expected an XML node" {:node node}))))

(declare render-node)

(defn- render-node [node pretty? depth preserve?]
  (cond
    (string? node) (escape-text node)
    (contains? node :comment) (str "<!--" (:comment node) "-->")
    (contains? node :cdata) (str "<![CDATA[" (:cdata node) "]]>")
    (contains? node :pi) (let [[target value] (:pi node)]
                           (str "<?" target (when (seq value) (str " " value)) "?>"))
    (:tag node)
    (let [{:keys [tag attrs content]} node
          preserve? (case (get attrs "xml:space") "preserve" true "default" false preserve?)
          markup? (some map? content)
          text? (some #(or (and (string? %) (or (not (str/blank? %)) (str/includes? % "\r")))
                           (and (map? %) (contains? % :cdata))) content)
          indent? (and pretty? markup? (not text?) (not preserve?))
          content (if indent? (remove #(and (string? %) (str/blank? %)) content) content)
          start (str "<" tag (apply str (for [[k v] (sort-by key attrs)]
                                          (str " " k "=\"" (escape-attribute v) "\""))) ">")
          inner (map #(render-node % pretty? (inc depth) preserve?) content)]
      (str start
           (if indent?
             (str "\n" (str/join (str "\n" (apply str (repeat (inc depth) "  ")))
                                 (cons (str (apply str (repeat (inc depth) "  ")) (first inner)) (rest inner)))
                  "\n" (apply str (repeat depth "  ")))
             (apply str inner))
           "</" tag ">"))
    :else (throw (ex-info "Expected an XML node" {:node node}))))

(defn- render-document [value pretty?]
  (let [document? (= :document (:type value))
        nodes (if document? (:content value) [value])]
    (str (when (and document? (:declaration? value))
           (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" (when pretty? "\n")))
         (str/join (if pretty? "\n" "") (map #(render-node % pretty? 0 false) nodes))
         (when pretty? "\n"))))

(defn marshal "Encode an element or document tree as compact XML, validating the result." [value]
  (let [document (.newDocument (parser))]
    (doseq [node (if (= :document (:type value)) (:content value) [value])]
      (validate-node! document node)))
  (let [encoded (render-document value false)]
    (unmarshal encoded)
    encoded))

(defn format "Indent element-only content without changing mixed text or xml:space content." [input]
  (render-document (unmarshal input) true))

(defn valid? [input] (internal/valid? unmarshal input))

(defn new-decoder "Return a buffered decoder for consecutive root elements, without a DTD." [input]
  (let [text (str/replace-first (internal/text input) #"^<\?xml\s[^?]*\?>" "")
        wrapped (unmarshal (str "<stream>" text "</stream>"))
        nodes (:content (first (:content wrapped)))]
    (when (some #(or (and (string? %) (not (str/blank? %)))
                     (and (map? %) (contains? % :cdata))) nodes)
      (throw (ex-info "XML character data outside an element" {})))
    (internal/document-decoder (filter :tag (filter map? nodes)))))

(defn new-encoder "Return a function that writes compact XML nodes to a caller-owned stream." [output]
  (fn [value] (internal/write-text! output (marshal value))))
