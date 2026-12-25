(ns clojure-libs.data.codecs-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure-libs.data.internal :as internal]
            [clojure-libs.data.json :as json]
            [clojure-libs.data.yaml :as yaml]
            [clojure-libs.data.toml :as toml]
            [clojure-libs.data.xml :as xml])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream StringReader StringWriter]
           [java.nio.charset StandardCharsets]
           [java.time LocalDate LocalDateTime LocalTime OffsetDateTime]))

(deftest json-format-policy
  (is (= (str "{\n  \"fraction\": 1.2300e+45,\n  \"n\": 9007199254740993,\n  \"z\": \"<>&\"\n}\n")
         (json/format "{\"z\":\"<>&\",\"n\":9007199254740993,\"fraction\":1.2300e+45}")))
  (is (= "{\"z\":1.2300e+45,\"a\":-0}" (json/compact " { \"z\" : 1.2300e+45, \"a\": -0 } ")))
  (is (= "{\"text\":\"\\u0061\"}" (json/compact " { \"text\" : \"\\u0061\" } ")))
  (let [encoded (json/marshal {"text" " x \\\" y "})]
    (is (= encoded (json/compact (str "\n " encoded " \t")))))
  (is (= "{\"a\":[],\"z\":\"<cafe & tea>\"}" (json/marshal {:z "<cafe & tea>" :a []})))
  (is (= "{}\n" (json/format "{}")))
  (is (= "[]\n" (json/format "[]")))
  (is (= {"decimal" 1.23M "large" 999999999999999999999999N}
         (json/unmarshal "{\"decimal\":1.23,\"large\":999999999999999999999999}")))
  (doseq [input ["null" "true" "\"text\"" "[1,2]" "{\"a\":{\"b\":1}}"]]
    (is (= (json/format input) (json/format (json/format input))))))

(deftest json-rejects-malformed-and-trailing-input
  (doseq [input ["" "{" "[1,]" "01" "NaN" "{} []" "{} trailing" "null true" "\"unterminated"]]
    (testing input
      (is (false? (json/valid? input)))
      (doseq [f [json/unmarshal json/format json/compact]]
        (is (thrown? Exception (f input))))))
  (doseq [value [##NaN ##Inf ##-Inf 1/2 (Object.)]]
    (is (thrown? Exception (json/marshal value))))
  (is (thrown? Exception (json/marshal {:a 1 "a" 2}))))

(deftest yaml-codec-and-stream-policy
  (is (= "outer:\n  value: 1\n" (yaml/marshal {"outer" {"value" 1}})))
  (is (= {"outer" {"value" 1}} (yaml/unmarshal (yaml/marshal {"outer" {"value" 1}}))))
  (is (= [{"one" 1} {"two" 2}] (yaml/documents "one: 1\n---\ntwo: 2\n")))
  (is (= "null\n---\nnull\n" (yaml/format "---\n---\n")))
  (is (yaml/valid? "one: 1\n---\ntwo: 2\n"))
  (is (= {"a" "*not-an-alias"} (yaml/unmarshal "# *a\na: '*not-an-alias'\n")))
  (is (= "# comment\nz: 2\na: 1\n" (yaml/format "# comment\nz: 2\na: 1\n")))
  (is (= (yaml/format "---\n---\n") (yaml/format (yaml/format "---\n---\n")))))

(deftest yaml-safe-boundaries
  (doseq [input ["" " \n" "[" "ok: true\n---\n[" "a: 1\na: 2\n"
                 "a: &x text\nb: *x" "&self [*self]" "!!java/object:java.lang.ProcessBuilder {}"
                 "!custom value" "a: true\n\tbroken: value"]]
    (testing input
      (is (false? (yaml/valid? input)))
      (is (thrown? Exception (yaml/format input)))))
  (is (thrown? Exception (yaml/unmarshal "one: 1\n---\ntwo: 2")))
  (is (thrown? Exception (yaml/unmarshal (str (apply str (repeat 55 "[")) "0" (apply str (repeat 55 "]")))))))

(deftest yaml-rejects-non-string-keys-consistently
  (doseq [input ["1: x\n" "true: x\n" "null: x\n" "[a, b]: x\n"
                 "outer:\n  1: x\n" "- {1: x}\n" "ok: true\n---\n1: x\n"]]
    (testing input
      (is (false? (yaml/valid? input)))
      (doseq [parse [yaml/unmarshal yaml/documents yaml/format yaml/new-decoder]]
        (is (thrown-with-msg? Exception #"keys must be strings" (parse input))))))
  (let [input "'1': x\n'yes': y\n"]
    (is (= {"1" "x" "yes" "y"} (yaml/unmarshal input)))
    (is (yaml/valid? input))
    (is (= (yaml/unmarshal input) (yaml/unmarshal (yaml/format input))))))

(deftest codecs-reject-unsupported-numbers-before-writing
  (doseq [value [1/2 (java.util.concurrent.atomic.AtomicInteger. 1)]
          nested [value [value] {"nested" value}]]
    (is (thrown-with-msg? Exception #"Unsupported codec value" (internal/to-java nested)))
    (doseq [[marshal new-encoder] [[yaml/marshal yaml/new-encoder] [toml/marshal toml/new-encoder]]]
      (is (thrown-with-msg? Exception #"Unsupported codec value" (marshal {"a" nested})))
      (let [output (StringWriter.)]
        (is (thrown-with-msg? Exception #"Unsupported codec value" ((new-encoder output) {"a" nested})))
        (is (= "" (str output))))))
  (doseq [number [(byte 1) (short 2) (int 3) (long 4) (biginteger 5) (bigint 6)
                  (float 1.5) (double 2.5) 3.5M]]
    (is (number? (internal/to-java number)))
    (is (yaml/valid? (yaml/marshal {"number" number})))
    (is (toml/valid? (toml/marshal {"number" number})))))

(deftest toml-codec-and-format-policy
  (is (= "a = 1\nz = 2\n" (toml/marshal {"z" 2 "a" 1})))
  (doseq [input ["" " \n\t" "# comment only"]]
    (is (toml/valid? input))
    (is (= "\n" (toml/format input))))
  (let [input "# comment\nz = 'last'\na=1\n[section]\nenabled=true\nports=[80,443]\n"
        formatted (toml/format input)]
    (is (not (str/includes? formatted "# comment")))
    (is (< (.indexOf formatted "a =") (.indexOf formatted "z =")))
    (is (str/includes? formatted "[section]"))
    (is (= {"z" "last" "a" 1 "section" {"enabled" true "ports" [80 443]}}
           (toml/unmarshal formatted)))
    (is (= formatted (toml/format formatted))))
  (is (= {"a.b" {"c.d" 2}} (toml/unmarshal (toml/marshal {"a.b" {"c.d" 2}}))))
  (doseq [input ["value = [" "a=1\na=2" "a=1 trailing" "value = 1\n---"]]
    (is (false? (toml/valid? input)))
    (is (thrown? Exception (toml/format input))))
  (is (thrown? Exception (toml/marshal [1 2]))))

(deftest toml-temporal-values-and-array-tables
  (let [input (str "offset = 1979-05-27T07:32:00Z\nlocal-date = 1979-05-27\n"
                   "local-time = 07:32:00\nlocal-date-time = 1979-05-27T07:32:00\n"
                   "[[products]]\nname='hammer'\n[[products]]\nname='nail'\n")
        decoded (toml/unmarshal input)
        formatted (toml/format input)]
    (is (instance? OffsetDateTime (get decoded "offset")))
    (is (instance? LocalDate (get decoded "local-date")))
    (is (instance? LocalTime (get decoded "local-time")))
    (is (instance? LocalDateTime (get decoded "local-date-time")))
    (is (= [{"name" "hammer"} {"name" "nail"}] (get decoded "products")))
    (is (str/includes? formatted "[[products]]"))
    (is (= decoded (toml/unmarshal formatted)))
    (is (= formatted (toml/format formatted)))))

(deftest xml-element-formatting
  (let [input "<root><group><item id=\"1\">x</item><empty/></group></root>"
        expected "<root>\n  <group>\n    <item id=\"1\">x</item>\n    <empty></empty>\n  </group>\n</root>\n"]
    (is (= expected (xml/format input)))
    (is (= expected (xml/format expected)))
    (is (= (xml/unmarshal input) (xml/unmarshal (xml/marshal (xml/unmarshal input)))))))

(deftest xml-mixed-content-namespaces-comments-and-cdata
  (doseq [input ["<p>Hello <b>world</b> and <i>XML</i>!</p>"
                 "<root xml:space=\"preserve\"> <a/> <b/> </root>"
                 "<p>before<![CDATA[<raw>&text]]><b>bold</b> after</p>"]]
    (let [formatted (xml/format input)]
      (is (= (str (xml/marshal (xml/unmarshal input)) "\n") formatted))
      (is (= formatted (xml/format formatted)))))
  (let [input "<?work now?><root xmlns:p=\"urn:p\" p:id=\"7\"><!-- note --><p:item> x &amp; y </p:item></root>"
        formatted (xml/format input)]
    (doseq [fragment ["<?work now?>" "xmlns:p=\"urn:p\"" "p:id=\"7\"" "<!-- note -->" "<p:item> x &amp; y </p:item>"]]
      (is (str/includes? formatted fragment)))
    (is (= formatted (xml/format formatted))))
  (is (str/starts-with? (xml/format "<?xml version=\"1.0\"?><root/>") "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")))

(deftest xml-safe-boundaries
  (doseq [input ["" " \n" "<!--none-->" "<a/><b/>" "text<root/>" "<root/>text"
                 " <?xml version=\"1.0\"?><root/>" "<root>" "</root>" "<p:root/>"
                 "<!DOCTYPE root><root/>"
                 "<!DOCTYPE root [<!ENTITY x SYSTEM 'file:///does-not-exist'>]><root>&x;</root>"
                 "<!DOCTYPE root SYSTEM 'https://example.invalid/blocked'><root/>"
                 "<root>&unknown;</root>"]]
    (testing input
      (is (false? (xml/valid? input)))
      (is (thrown? Exception (xml/format input)))))
  (is (thrown? Exception (xml/unmarshal (str (apply str (repeat 101 "<a>")) (apply str (repeat 101 "</a>"))))))
  (is (thrown? Exception (xml/marshal {:tag "root" :attrs {} :content [{:comment "invalid--comment"}]}))))

(deftest xml-rejects-structural-injection-before-rendering
  (doseq [node [{:comment "x--><injected/><!--x"}
                {:comment "trailing-"}
                {:cdata "x]]><injected/><![CDATA[x"}
                {:pi ["work" "x?><injected/><?work x"]}
                {:pi ["work injected" "data"]}
                {:pi ["xMl" "version='1.0'"]}
                {:tag "root" :attrs {"x=\"1\" injected" "value"} :content []}
                {:tag "a:b:c" :attrs {} :content []}
                {:tag "p:1invalid" :attrs {"xmlns:p" "urn:p"} :content []}
                {:tag "root injected" :attrs {} :content []}]]
    (let [value {:tag "root" :attrs {} :content [node]}
          rendered? (atom false)
          output (StringWriter.)]
      (is (thrown? Exception (xml/marshal value)))
      (is (thrown? Exception ((xml/new-encoder output) value)))
      (is (= "" (str output)))
      (with-redefs-fn {#'clojure-libs.data.xml/render-document
                       (fn [& _] (reset! rendered? true) "<root/>")}
        #(is (thrown? Exception (xml/marshal value))))
      (is (false? @rendered?))))
  (let [value {:tag "café" :attrs {"xmlns:p" "urn:p" "p:id" "7"}
               :content [{:comment "safe comment-\n"} {:cdata "<safe>&text"} {:pi ["work" "safe data"]}]}]
    (is (= value (first (:content (xml/unmarshal (xml/marshal value))))))))

(deftest xml-preserves-carriage-return-character-references
  (doseq [input ["<p>a&#13;b</p>" "<p>&#13;</p>" "<p>&#13;<b/></p>"
                 "<p xml:space='preserve'>&#13;<b/> &#13;</p>"]]
    (let [expected (xml/unmarshal input)
          formatted (xml/format input)]
      (is (str/includes? formatted "&#13;"))
      (is (= expected (xml/unmarshal formatted)))
      (is (= expected (xml/unmarshal (xml/marshal expected))))
      (is (= formatted (xml/format formatted))))))

(deftest xml-stream-rejects-outside-cdata
  (doseq [input ["<![CDATA[discarded]]><root/>" "<root/><![CDATA[discarded]]>"
                 "<![CDATA[ ]]><root/>" "<a/><![CDATA[]]><b/>"]]
    (is (thrown-with-msg? Exception #"outside an element" (xml/new-decoder input))))
  (let [decode (xml/new-decoder "<!--before--><root><![CDATA[kept]]></root><?work now?><item/>")]
    (is (= [{:cdata "kept"}] (:content (decode))))
    (is (= "item" (:tag (decode))))
    (is (= xml/eof (decode)))))

(deftest codec-streams-and-ownership
  (doseq [[marshal unmarshal] [[json/marshal json/unmarshal] [yaml/marshal yaml/unmarshal] [toml/marshal toml/unmarshal]]]
    (let [value {"name" "Ada" "items" [1 2]}
          bytes (.getBytes ^String (marshal value) StandardCharsets/UTF_8)
          closed? (atom false)
          input (proxy [ByteArrayInputStream] [bytes] (close [] (reset! closed? true)))]
      (is (= value (unmarshal input)))
      (is (= value (unmarshal bytes)))
      (is (= value (unmarshal (StringReader. (marshal value)))))
      (is (false? @closed?))))
  (doseq [[new-encoder new-decoder] [[json/new-encoder json/new-decoder] [yaml/new-encoder yaml/new-decoder]]]
    (let [output (ByteArrayOutputStream.)
          encode (new-encoder output)]
      (encode {"a" 1})
      (encode {"b" 2})
      (let [decode (new-decoder (.toByteArray output))]
        (is (= {"a" 1} (decode)))
        (is (= {"b" 2} (decode)))
        (is (= internal/eof (decode)))
        (is (= internal/eof (decode))))))
  (let [decode (json/new-decoder "1 null true")]
    (is (= 1 (decode))) (is (nil? (decode))) (is (true? (decode))) (is (= json/eof (decode))))
  (let [output (StringWriter.)
        encode (xml/new-encoder output)]
    (encode {:tag "item" :attrs {} :content ["a"]})
    (encode {:tag "item" :attrs {} :content ["b"]})
    (let [decode (xml/new-decoder (str output))]
      (is (= ["a"] (:content (decode))))
      (is (= ["b"] (:content (decode))))
      (is (= xml/eof (decode)))))
  (let [output (StringWriter.)]
    ((toml/new-encoder output) {"name" "Ada"})
    (let [decode (toml/new-decoder (str output))]
      (is (= {"name" "Ada"} (decode)))
      (is (= toml/eof (decode))))))

(deftest input-and-writer-errors
  (doseq [parse [json/unmarshal yaml/unmarshal toml/unmarshal xml/unmarshal]]
    (is (thrown? Exception (parse (byte-array [(unchecked-byte 0xc3) (unchecked-byte 0x28)]))))
    (with-redefs [internal/max-input-chars 4]
      (is (thrown-with-msg? Exception #"limit" (parse "too long")))))
  (doseq [new-encoder [json/new-encoder yaml/new-encoder toml/new-encoder]]
    (let [out (proxy [StringWriter] [] (write [& _] (throw (java.io.IOException. "write failed"))))]
      (is (thrown? Exception ((new-encoder out) {"a" 1}))))))
