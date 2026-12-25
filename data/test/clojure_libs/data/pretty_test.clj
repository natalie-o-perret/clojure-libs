(ns clojure-libs.data.pretty-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure-libs.data.pretty :as pretty]
            [clojure-libs.data.json :as json]
            [clojure-libs.data.yaml :as yaml]
            [clojure-libs.data.toml :as toml])
  (:import [java.io StringWriter]))

(deftest headings
  (doseq [[input expected] {"snake_case" "Snake Case" "spinal-case" "Spinal Case"
                            "camelCase" "Camel Case" "PascalCase" "Pascal Case"
                            "HTTPServerID" "HTTP Server ID" "IPv6Address" "IPv6 Address"}]
    (is (= expected (pretty/title input)))))

(deftest nested-rendering-and-byte-columns
  (let [value {"catalog" {"name" "Example Press"}
               "publications" [{"id" "pub-001" "title" "Field Notes" "file_bytes" 8388608}
                               {"id" "pub-002" "title" "Short Stories" "file_bytes" 4194304}]}
        expected (str "├── Catalog\n│   └── Name: Example Press\n"
                      "├──────────────────────────────────────╮\n│ Publications                         │\n"
                      "├────────────┬─────────┬───────────────┤\n│ File Bytes │ Id      │ Title         │\n"
                      "├────────────┼─────────┼───────────────┤\n│      8 MiB │ pub-001 │ Field Notes   │\n"
                      "├────────────┼─────────┼───────────────┤\n│      4 MiB │ pub-002 │ Short Stories │\n"
                      "╰────────────┴─────────┴───────────────╯\n")]
    (is (= expected (pretty/render value)))
    (is (= expected (pretty/tree value)))
    (doseq [[encode decode] [[json/marshal json/unmarshal] [yaml/marshal yaml/unmarshal] [toml/marshal toml/unmarshal]]]
      (is (= expected (pretty/render (decode (encode value))))))
    (let [output (StringWriter.)]
      (is (nil? (pretty/render output value)))
      (is (= expected (str output))))))

(deftest tree-order-empty-containers-and-shared-values
  (is (= "├── Alerts: []\n└── Metadata: {}\n"
         (pretty/render {"alerts" [] "metadata" {}})))
  (let [shared {"name" "same"}
        rendered (pretty/render {"left" shared "right" shared})]
    (is (= 2 (count (re-seq #"Name: same" rendered)))))
  (let [rendered (pretty/render {"catalog" {"owner" {"name" "Alex"} "name" "demo"
                                            "sections" [{"name" "fiction" "books" [{"id" "book-1" "status" "available"}
                                                                                   {"id" "book-2" "status" "borrowed"}]}]}})]
    (doseq [fragment ["└── Catalog" "    ├── Name: demo" "    ├── Owner" "    │   └── Name: Alex"
                      "    └── Sections" "        └── Item 1" "book-1" "book-2"]]
      (is (str/includes? rendered fragment))))
  (is (str/includes? (pretty/tree [{"owner" {"name" "A"}} {"owner" {"name" "B"}}]) "Items\n├── Item 1")))

(deftest table-order-constants-wrapping-and-missing-cells
  (let [rendered (pretty/render {"source" "fixture"
                                 "publications" [{"id" "pub-b" "active" false "pages" 320 "size_bytes" 33554432
                                                  "formats" ["print" "ebook"] "featured" true}
                                                 {"id" "pub-a" "active" true "pages" 144 "size_bytes" 8388608
                                                  "formats" ["ebook"] "featured" true}]
                                 "warnings" [{"code" "stale" "message" "Delayed"}]})]
    (doseq [fragment ["Source=fixture" "Featured: true" "│ Publications" "Active" "Pages" "32 MiB"
                      "print, ebook" "│ Warnings" "Delayed"]]
      (is (str/includes? rendered fragment)))
    (is (< (.indexOf rendered "pub-b") (.indexOf rendered "pub-a"))))
  (let [values ["hardcover" "paperback" "ebook" "audiobook" "large-print" "braille" "serial" "archive"]
        output (pretty/table [{"id" "a" "formats" values} {"id" "b"}])]
    (doseq [value values] (is (str/includes? output value))))
  (is (= "A=1\n" (pretty/table [{"a" 1} {"a" 1}])))
  (is (= "(empty)\n" (pretty/table [])))
  (is (= 1 (count (set (map count (str/split-lines (pretty/table "a long table title" [{"x" 1}])))))))
  (is (str/includes? (pretty/table [{"memory" 1048576} {"memory" 2097152}]) "1 MiB"))
  (is (not (str/includes? (pretty/table [{"memory" 1048577} {"memory" 2097152}]) "MiB"))))

(deftest deterministic-output-fallback-and-writer-errors
  (is (= "[\n  \"one\",\n  \"two\"\n]\n" (pretty/render ["one" "two"])))
  (is (= "null\n" (pretty/render nil)))
  (is (= (pretty/render {"a" 1 "z" 2}) (pretty/render (array-map "z" 2 "a" 1))))
  (is (= (pretty/render {"a" 1}) (pretty/render [{"a" 1}])))
  (let [output (StringWriter.)]
    (is (thrown? Exception (pretty/render output (Object.))))
    (is (= "" (str output))))
  (let [output (proxy [StringWriter] [] (write [& _] (throw (java.io.IOException. "write failed"))))]
    (is (thrown? Exception (pretty/render output {"a" 1})))))

(deftest terminal-controls-are-escaped-in-values-keys-and-headings
  (let [controls (apply str (map char (concat (range 32) (range 127 160))))
        payload (str (char 27) "]52;c;Zm9v" (char 7))
        safe? #(not-any? (fn [ch] (and (not= ch \newline) (Character/isISOControl ^char ch))) %)]
    (doseq [render [#(pretty/render {"message" %})
                    #(pretty/tree {"message" %})
                    #(pretty/table [{"message" %}])
                    #(pretty/table [{"message" %} {"message" %}])
                    #(pretty/render {"metadata" % "items" [{"id" 1}]})]]
      (let [output (render payload)]
        (is (safe? output))
        (is (str/includes? output "\\u001b"))
        (is (str/includes? output "\\u0007"))))
    (doseq [render [#(pretty/render {% "value"})
                    #(pretty/tree {% {"nested" "value"}})
                    #(pretty/table [{% "value"}])
                    #(pretty/table % [{"id" 1}])
                    #(pretty/render {"metadata" "value" % [{"id" 1}]})
                    pretty/title]]
      (let [output (render controls)]
        (is (safe? output))
        (doseq [code (concat (range 32) (range 127 160))]
          (is (str/includes? output (format "\\u%04x" code))))))
    (doseq [render [#(pretty/render [%]) #(pretty/render {"value" %})
                    #(pretty/tree {"value" %}) #(pretty/table [{"value" %}])]]
      (is (safe? (render controls))))))
