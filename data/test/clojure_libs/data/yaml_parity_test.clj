(ns clojure-libs.data.yaml-parity-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure-libs.data.internal :as internal]
            [clojure-libs.data.yaml :as yaml])
  (:import [java.io ByteArrayInputStream StringReader StringWriter]
           [java.nio.charset StandardCharsets]
           [java.sql Timestamp]
           [java.time Instant]))

(defn- stable-format [input]
  (let [output (yaml/format input)]
    (is (.endsWith output "\n"))
    (is (= output (yaml/format output)))
    (is (= (yaml/documents input) (yaml/documents output)))
    output))

(deftest format-preserves-ordered-nodes-and-comments-across-documents
  (let [input (str "# first\nz: &item \"quoted\" # inline\n# before a\na: 'yes'\n"
                   "--- # second\n# next\nlist:\n    - value\n# last\n")
        output (stable-format input)]
    (doseq [fragment ["# first\n" "z: &item \"quoted\" # inline" "# before a\n" "a: 'yes'"
                      "\n---\n" "# second\n" "# next\n" "list:\n  - value\n" "# last\n"]]
      (is (str/includes? output fragment)))
    (is (< (.indexOf output "z:") (.indexOf output "a:")))
    (is (= 2 (count (yaml/documents output))))))

(deftest format-retains-document-boundary-and-empty-document-comments
  (doseq [input ["# before\n---\n# empty\n--- # second\n# next\n"
                 "value: 1\n...\n# after end\n"
                 "x: 1\n... # end inline\n# after\n--- # next inline\ny: 2\n"]]
    (let [output (stable-format input)
          comments (re-seq #"#[^\n]*" input)]
      (doseq [comment comments]
        (is (= 1 (count (filter #{comment} (re-seq #"#[^\n]*" output))))))
      (is (not (str/includes? output "...")))))
  (is (= "null\n---\nnull\n" (stable-format "---\n---\n")))
  (is (= "null\n---\nnull\n---\nnull\n" (stable-format "---\n---\n---\n"))))

(deftest format-preserves-flow-quoting-and-block-scalar-styles
  (let [input (str "\"quoted key\": {z: \"yes\", a: 'off'} # inline map\n"
                   "items: [one, 'true', {last: 2, first: 1}]\n"
                   "literal: |- # literal\n    line one\n    line two\n"
                   "folded: >- # folded\n    line one\n    line two\n"
                   "keep: |+\n    tail\n\n")
        output (stable-format input)]
    (doseq [fragment ["\"quoted key\": {z: \"yes\", a: 'off'} # inline map"
                      "items: [one, 'true', {last: 2, first: 1}]"
                      "literal: |- # literal\n  line one\n  line two\n"
                      "folded: >- # folded" "keep: |+\n  tail\n\n"]]
      (is (str/includes? output fragment))))
  (doseq [input ["'yes'\n---\n\"off\"\n---\n[one, two]\n"
                 "word: !!str 'yes'\nflag: !!bool \"true\"\n"
                 "value: 'one\n\n  two'\n"]]
    (stable-format input)))

(deftest format-preserves-plain-built-in-tags-and-leading-zero-scalars
  (doseq [input ["value: !!str yes # inline\n" "value: 0777\n" "value: 08\n"
                 "[!!str yes, 0777, !!int 0777, !!float 08]\n"
                 "!!null null\n" "!!null \"\"\n" "!!bool TRUE\n" "!!int 000\n"
                 "!!timestamp 2026-1-2t3:4:5.123456789Z\n"
                 "!!set {a: null, b: null}\n" "!!omap [{a: 1}, {b: 2}]\n"
                 "!!pairs [{a: 1}, {a: 2}]\n" "!!map foo\n" "!!str {a: 1}\n"
                 "emoji😀: 0777 # note\nother: !!str yes\n---\nnext: 08\n"]]
    (is (= input (stable-format input))))
  (is (= "&name !!str yes\n" (stable-format "!!str &name yes\n"))))

(deftest untyped-boolean-null-and-quoted-scalar-resolution
  (doseq [literal ["yes" "Yes" "YES" "no" "No" "NO" "on" "On" "ON" "off" "Off" "OFF"
                   "y" "Y" "n" "N" "tRuE" "fAlSe" "nUlL" "NaN" "Inf" "+.nan" "-.nan"]]
    (testing literal
      (is (= literal (yaml/unmarshal literal)))
      (is (= literal (yaml/unmarshal (yaml/format literal))))))
  (doseq [[literal expected] [["true" true] ["True" true] ["TRUE" true]
                              ["false" false] ["False" false] ["FALSE" false]
                              ["null" nil] ["Null" nil] ["NULL" nil] ["~" nil]]]
    (is (= expected (yaml/unmarshal literal))))
  (doseq [literal ["true" "false" "null" "0o77" "0777" "08" "1e3" "1:20" "2026-01-02"]
          quote ["'" "\""]]
    (let [input (str "value: " quote literal quote "\n")]
      (is (= {"value" literal} (yaml/unmarshal input)))
      (is (str/includes? (stable-format input) (str quote literal quote)))))
  (is (= {"yes" "on" "no" "off"} (yaml/unmarshal "yes: on\nno: off\n")))
  (is (yaml/valid? "on: yes\nOFF: no\n"))
  (is (false? (yaml/valid? "yes: one\n'yes': two\n"))))

(deftest untyped-numeric-radix-and-sexagesimal-resolution
  (doseq [[literal expected] [["0777" 511] ["0o77" 63] ["0O77" 63] ["+0o77" 63] ["-0o77" -63]
                              ["0b101" 5] ["0B101" 5] ["-0B101" -5] ["0XFF" 255]
                              ["0x_FF" 255] ["1__0" 10] ["1_000" 1000]]]
    (is (= expected (yaml/unmarshal literal)))
    (is (= literal (str/trim (yaml/format literal)))))
  (doseq [[literal expected] [["08" 8.0] ["0_8" 8.0] ["1e3" 1000.0] ["-1.25e2" -125.0]]]
    (let [value (yaml/unmarshal literal)]
      (is (instance? Double value))
      (is (= expected value))))
  (doseq [literal ["1:20" "1:20.5" "_12" "0b102" "0x1g"]]
    (is (= literal (yaml/unmarshal literal))))
  (is (Double/isNaN (yaml/unmarshal ".nan")))
  (is (= Double/POSITIVE_INFINITY (yaml/unmarshal ".inf")))
  (is (= Double/NEGATIVE_INFINITY (yaml/unmarshal "-.inf")))
  (doseq [value ["yes" "off" "08" "0o77" "true" "null" "1:20"]]
    (is (= {"value" value} (yaml/unmarshal (yaml/marshal {"value" value}))))))

(deftest untyped-timestamps-follow-the-supported-go-forms
  (doseq [literal ["2026-01-02" "2026-1-2" "2026-1-2T3:4:5Z" "2026-1-2t3:4:5Z"
                   "2026-1-2 3:4:5"]]
    (let [value (yaml/unmarshal literal)
          expected (if (str/includes? literal ":") "2026-01-02T03:04:05Z" "2026-01-02T00:00:00Z")]
      (is (instance? java.util.Date value))
      (is (= (Instant/parse expected) (.toInstant ^java.util.Date value)))))
  (doseq [literal ["2026-02-30" "2026-13-01" "2026-01-02T03:04:05" "2001-12-14 21:59:43.10 -5"]]
    (is (= literal (yaml/unmarshal literal))))
  (let [input "timestamp: 2026-01-02T03:04:05.123456789Z\n"]
    (is (= input (stable-format input)))))

(deftest invalid-later-documents-and-explicit-tags-fail-before-output
  (doseq [suffix ["[" "duplicate: 1\nduplicate: 2\n" "a: &x text\nb: *x\n"
                  "!!java/object:java.lang.ProcessBuilder {}" "!custom text" "1: x\n"
                  "value: !!bool yes\n" "value: !!float 1:20\n" "value: !!int 08\n"]]
    (let [input (str "ok: true\n---\n" suffix)]
      (is (false? (yaml/valid? input)))
      (doseq [parse [yaml/unmarshal yaml/documents yaml/format yaml/new-decoder]]
        (is (thrown? Exception (parse input))))))
  (is (= 63 (yaml/unmarshal "!!int 0o77")))
  (is (thrown? Exception (yaml/format (str "value: " (apply str (repeat 55 "[")) "0" (apply str (repeat 55 "]"))))))
  (with-redefs [internal/max-input-chars 4]
    (is (thrown-with-msg? Exception #"limit" (yaml/format "# too long\nx: 1\n")))))

(deftest streams-retain-safe-loading-eof-and-caller-ownership
  (let [closed? (atom false)
        input (proxy [ByteArrayInputStream] [(.getBytes "# note\nyes: off\n---\nno: on\n" StandardCharsets/UTF_8)]
                (close [] (reset! closed? true)))
        decode (yaml/new-decoder input)]
    (is (= {"yes" "off"} (decode)))
    (is (= {"no" "on"} (decode)))
    (is (= yaml/eof (decode)))
    (is (= yaml/eof (decode)))
    (is (false? @closed?)))
  (let [output (StringWriter.)
        encode (yaml/new-encoder output)]
    (encode {"yes" "off"})
    (encode {"no" "on"})
    (is (= [{"yes" "off"} {"no" "on"}] (yaml/documents (str output)))))
  (doseq [value [1/2 (java.util.concurrent.atomic.AtomicInteger. 1)]]
    (is (thrown? Exception (yaml/marshal {"value" value}))))
  (is (= "# comment\nz: 2\na: 1\n" (yaml/format (StringReader. "# comment\nz: 2\na: 1\n")))))

(deftest signed-unsigned-and-overflow-scalar-treatment
  (doseq [[literal expected] [["9223372036854775807" Long/MAX_VALUE]
                              ["-9223372036854775808" Long/MIN_VALUE]
                              ["9223372036854775808" (biginteger "9223372036854775808")]
                              ["18446744073709551615" (biginteger "18446744073709551615")]
                              ["0xffffffffffffffff" (biginteger "18446744073709551615")]
                              ["18446744073709551616" 1.8446744073709552E19]
                              ["+18446744073709551615" 1.8446744073709552E19]
                              ["-9223372036854775809" -9.223372036854776E18]
                              ["0x10000000000000000" "0x10000000000000000"]
                              ["1e309" "1e309"] ["1e-9999" 0.0]
                              ["0x-1" "0x-1"] ["0x+1" "0x+1"] ["0B-1" "0B-1"]
                              ["0O+1" "0O+1"] ["-0x+1" "-0x+1"] ["+0b-1" "+0b-1"]
                              ["0b-1" -1] ["0o-77" -63] [".1_0" 0.1] [".1__0" ".1__0"]]]
    (testing literal
      (doseq [input [literal (str "value: " literal) (str "[" literal "]")]]
        (let [decoded (yaml/unmarshal input)
              value (cond (map? decoded) (get decoded "value") (vector? decoded) (first decoded) :else decoded)]
          (is (= expected value))
          (is (= (class expected) (class value)))))
      (stable-format literal)))
  (is (= Long/MIN_VALUE (Double/doubleToRawLongBits (yaml/unmarshal "-0.0"))))
  (doseq [literal ["!!int 18446744073709551616" "!!float 9223372036854775808"
                   "!!float 18446744073709551615" "!!float 1e309"]]
    (is (false? (yaml/valid? literal)))
    (is (thrown? Exception (yaml/format literal))))
  (is (= 1.8446744073709552E19 (yaml/unmarshal "!!float 18446744073709551616")))
  (is (thrown? Exception (yaml/marshal (biginteger "18446744073709551616"))))
  (is (= 1.0 (yaml/unmarshal (yaml/marshal 1M)))))

(deftest timestamp-nanoseconds-offsets-and-calendar-boundaries
  (doseq [[literal expected] [["2026-01-02T03:04:05.123456789123Z" "2026-01-02T03:04:05.123456789Z"]
                              ["2026-01-02T03:04:05,123456789123Z" "2026-01-02T03:04:05.123456789Z"]
                              ["2026-01-02T03:04:05+24:00" "2026-01-01T03:04:05Z"]
                              ["2026-01-02T03:04:05+23:59" "2026-01-01T03:05:05Z"]
                              ["2026-01-02T03:04:05+00:60" "2026-01-02T02:04:05Z"]
                              ["2026-1-2  3:4:5" "2026-01-02T03:04:05Z"]
                              ["0000-1-2" "0000-01-02T00:00:00Z"]
                              ["0000-1-1T00:00:00+24:60" "-0001-12-30T23:00:00Z"]
                              ["9999-12-31T23:59:59-24:60" "+10000-01-02T00:59:59Z"]]]
    (testing literal
      (doseq [input [literal (str "time: " literal)
                     (str "[" (if (str/includes? literal ",") (str "!!timestamp \"" literal "\"") literal) "]")]]
        (let [decoded (yaml/unmarshal input)
              value (cond (map? decoded) (get decoded "time") (vector? decoded) (first decoded) :else decoded)
              encoded (yaml/marshal decoded)
              restored (yaml/unmarshal encoded)
              restored (cond (map? restored) (get restored "time") (vector? restored) (first restored) :else restored)]
          (is (instance? Timestamp value))
          (is (= (Instant/parse expected) (.toInstant ^Timestamp value)))
          (is (= (.toInstant ^Timestamp value) (.toInstant ^Timestamp restored)))
          (is (= (:clojure-libs.data.yaml/offset-seconds (meta value))
                 (:clojure-libs.data.yaml/offset-seconds (meta restored))))))
      (stable-format literal)))
  (doseq [literal ["2026-001-02" "2026-01-002" "2026-01-02T03:04:05+25:00"
                   "2026-01-02T03:04:05+00:61" "2026-01-02T24:00:00Z"]]
    (is (= literal (yaml/unmarshal literal)))))

(deftest version-tag-directives-and-non-specific-tags
  (doseq [version ["1.0" "1.2" "1.3" "2.0"]]
    (let [input (str "%YAML " version "\n---\nx: on\n")]
      (is (false? (yaml/valid? input)))
      (is (thrown? Exception (yaml/format input)))))
  (is (= "x: on\n" (stable-format "%YAML 1.1\n---\nx: on\n")))
  (is (= "x: !!str yes\n" (stable-format "%TAG !e! tag:yaml.org,2002:\n---\nx: !e!str yes\n")))
  (doseq [input ["%BOGUS ignored\n---\nx: on\n"
                 "%TAG !e! tag:yaml.org,2002:\n---\nx: !e!str yes\n---\ny: !e!str no\n"]]
    (is (false? (yaml/valid? input)))
    (is (thrown? Exception (yaml/format input))))
  (doseq [end ["" "...\n" "... # end\n# between\n...\n"]
          directive ["%TAG !e! tag:yaml.org,2002:\n" "%YAML 1.1\n%TAG !e! tag:yaml.org,2002:\n"]]
    (let [input (str directive "---\nx: !e!str yes\n" end directive "---\ny: !e!str no\n")
          decode (yaml/new-decoder input)]
      (is (= [{"x" "yes"} {"y" "no"}] (yaml/documents input)))
      (stable-format input)
      (is (= {"x" "yes"} (decode)))
      (is (= {"y" "no"} (decode)))
      (is (= yaml/eof (decode)))))
  (doseq [[input expected output] [["! true" true "true\n"]
                                   ["! \"true\"" "true" "\"true\"\n"]
                                   ["! '0777'" "0777" "'0777'\n"]
                                   ["! 0777" 511 "0777\n"]]]
    (is (= expected (yaml/unmarshal input)))
    (is (= {"😀" expected} (yaml/unmarshal (str "😀: " input))))
    (is (= output (stable-format input)))))

(deftest parser-restarts-still-require-valid-document-boundaries
  (doseq [input ["{} []" "{}\n[]" "{}\n...\n[]" "x: 1\n...\ny: 2\n"
                 "x: 1\n---\n[] {}" "x: 1\n...\n%YAML 1.1\ny: 2\n"
                 "%TAG !e! tag:yaml.org,2002:\n%TAG !e! tag:yaml.org,2002:\n---\nx: !e!str yes\n"
                 "%YAML 1.1\n%YAML 1.1\n---\nx: yes\n"]]
    (is (false? (yaml/valid? input)))
    (doseq [parse [yaml/documents yaml/format yaml/new-decoder]]
      (is (thrown? Exception (parse input)))))
  (is (= [true "true"] (yaml/unmarshal "! [true, ! \"true\"]")))
  (is (= {"v" "0777"} (yaml/unmarshal "! {v: ! '0777'}"))))

(deftest binary-values-use-standard-base64-and-preserve-raw-octets
  (is (= "Hello" (yaml/unmarshal "!!binary SGVsbG8=")))
  (is (= "!!binary SGVsbG8=\n" (stable-format "!!binary SGVsbG8=")))
  (let [value (yaml/unmarshal "!!binary /wA=")]
    (is (bytes? value))
    (is (= [-1 0] (vec value)))
    (is (= (vec value) (vec (yaml/unmarshal (yaml/marshal value)))))
    (is (= "value: !!binary /wA=\n" (yaml/format "value: !!binary /wA=\n"))))
  (doseq [input ["!!binary SGVsbG8" "!!binary 'SG Vs bG8='" "!!binary SGVsbG8==="]]
    (is (false? (yaml/valid? input)))))

(deftest syntax-budget-is-checked-before-construction
  (with-redefs-fn {#'clojure-libs.data.yaml/max-syntax-tokens 10}
    #(doseq [parse [yaml/unmarshal yaml/documents yaml/format yaml/new-decoder]
             input ["[1, 2, 3, 4, 5, 6, 7]" "a\n---\nb\n---\nc\n---\nd\n---\ne\n"]]
       (is (thrown-with-msg? Exception #"syntax token limit" (parse input)))))
  (doseq [input ["x: &item 'safe'\ny: *item" "!custom {a: 1}" "!!java/object:java.lang.ProcessBuilder {}"]]
    (is (false? (yaml/valid? input)))))

(deftest multiline-and-tab-scalar-normalisation-matches-go
  (doseq [[input expected] [["value: 'one\ttwo'\n" "value: \"one\\ttwo\"\n"]
                            ["foo\n\n  bar\n" "|-\n  foo\n  bar\n"]
                            ["value: foo\n\n  bar\n" "value: |-\n  foo\n  bar\n"]
                            ["[foo\n\n bar]\n" "[\"foo\\nbar\"]\n"]
                            ["value: !!str foo\n\n  bar\n" "value: !!str |-\n  foo\n  bar\n"]
                            ["v: |- # literal\n  one\tfoo\n" "v: |- # literal\n  one\tfoo\n"]
                            ["v: >- # folded\n  one\tfoo\n" "v: >- # folded\n  one\tfoo\n"]]]
    (is (= expected (stable-format input))))
  (let [characters (apply str (map char (range 0xe000 0xf900)))
        input (str "characters: '" characters "'\nbody: |-\n  one\ttwo\n")]
    (is (= input (stable-format input))))
  (let [input "escaped: \"\\ue000\"\nbody: |-\n  one\ttwo\n"]
    (is (= "\ue000" (get (yaml/unmarshal (stable-format input)) "escaped")))))
