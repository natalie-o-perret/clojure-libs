(ns clojure-libs.data.anonymize-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure-libs.data.anonymize :as anonymize]))

(def uuid "11111111-2222-4333-8444-555555555555")

(deftest identifier-name-rules
  (doseq [name ["id" "IDs" "organization_id" "instance-id" "request.id" "instanceId"
                "resourceUUID" "identifiers" "ownerIdentifiers" :organization_id]]
    (is (anonymize/identifier-name? name)))
  (doseq [name ["valid" "grid" "openid" "identity" "name" "someidentifier"]]
    (is (not (anonymize/identifier-name? name)))))

(deftest identifiers-share-mapping-across-values-and-keys
  (let [input {"id" uuid "name" "example-volume" "owner" {"id" uuid}
               "items" [{"instanceId" "instance-7" "numeric_id" (long 42)}
                        {"instanceId" "instance-7" "numeric_id" (long 42)}]
               "by_id" {uuid "present"}}
        output (anonymize/identifiers input)
        replacement (get output "id")
        [first-item second-item] (get output "items")]
    (is (not= uuid replacement))
    (is (re-matches #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}" replacement))
    (is (= replacement (get-in output ["owner" "id"])))
    (is (= "present" (get-in output ["by_id" replacement])))
    (is (= first-item second-item))
    (is (not= "instance-7" (get first-item "instanceId")))
    (is (not= 42 (get first-item "numeric_id")))
    (is (= "example-volume" (get output "name")))
    (is (= uuid (get input "id")))))

(deftest identifiers-retain-number-types-signs-and-digit-length
  (let [numbers [(byte 12) (short -123) (int 234) (long -12345) (biginteger 12345)
                 (bigint 9876543210) (float 1234) (double -1234) 1E+3M 123.00M]
        output (anonymize/identifiers {"ids" numbers})]
    (doseq [[original replacement] (map vector numbers (get output "ids"))]
      (is (= (class original) (class replacement)))
      (is (not= original replacement))
      (is (= (neg? original) (neg? replacement)))
      (is (= (count (str original)) (count (str replacement)))))
    (is (= 2 (.scale ^java.math.BigDecimal (last (get output "ids")))))))

(deftest identifiers-retain-shapes-and-untargeted-values
  (let [upper "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
        input {"uuid" upper "checksum" "ABCDEF0123456789"
               "ids" ["alpha-1" "alpha-1"] "requestId" "Abc_12-X"
               "fractional_id" 1.5 "boolean_id" true "empty_id" "" "punctuation_id" "---"
               "nonfinite_id" ##Inf "nil_id" nil "name" "leave me"}
        output (anonymize/identifiers input)]
    (is (= (str/upper-case (get output "uuid")) (get output "uuid")))
    (is (not= upper (get output "uuid")))
    (is (re-matches #"[0-9A-Fa-f]{16}" (get output "checksum")))
    (is (= (first (get output "ids")) (second (get output "ids"))))
    (is (not= "alpha-1" (first (get output "ids"))))
    (is (re-matches #"[A-Z][a-z]{2}_[0-9]{2}-[A-Z]" (get output "requestId")))
    (doseq [key ["fractional_id" "boolean_id" "empty_id" "punctuation_id" "nonfinite_id" "nil_id" "name"]]
      (is (= (get input key) (get output key))))
    (is (= "Abc_12-X" (get input "requestId")))))

(deftest call-local-state-and-typed-identifiers
  (let [input {:ids ["repeated-1" "repeated-1"] :numeric_id (long 42)}
        a (anonymize/identifiers input)
        b (anonymize/identifiers input)]
    (is (= (first (:ids a)) (second (:ids a))))
    (is (not= (:ids a) (:ids b)))
    (is (instance? Long (:numeric_id a))))
  (is (= {"id" 1/2} (anonymize/identifiers {"id" 1/2}))))

(deftest collision-detection-and-bounded-retries
  (with-redefs-fn {#'clojure-libs.data.anonymize/random-like (fn [_ _] "same")}
    #(is (thrown-with-msg? Exception #"collision"
                           (anonymize/identifiers {"ids" ["first" "second"]})))))

(deftest equal-decimal-identifiers-preserve-occurrence-scales
  (doseq [values [[1.0M 1.00M 1.000M 1.0M]
                  [0.0M 0.00M 0.000M 0.0M]
                  [1000.0M 1E+3M 1000.00M]
                  [1E+3M 1000.00M 1000.0M]]]
    (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal (fn [_ _] "2")}
      #(let [result (get (anonymize/identifiers {"ids" values}) "ids")]
         (is (apply = result))
         (is (not= (first values) (first result)))
         (is (= (mapv (fn [value] (.scale ^java.math.BigDecimal value)) values)
                (mapv (fn [value] (.scale ^java.math.BigDecimal value)) result)))))))

(deftest negative-identifiers-retry-zero-and-retain-type
  (doseq [original [(byte -1) (short -1) (int -1) (long -1) (biginteger -1) (bigint -1)
                    (float -1) (double -1) -1.0M]]
    (let [calls (atom 0)]
      (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                       (fn [_ _] (if (= 1 (swap! calls inc)) "-0" "-2"))}
        #(let [result (get (anonymize/identifiers {"id" original}) "id")]
           (is (= (class original) (class result)))
           (is (neg? result))
           (is (== -2 result))))
      (is (= 2 @calls))))
  (let [calls (atom 0)]
    (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                     (fn [_ _] (swap! calls inc) "-0")}
      #(is (thrown-with-msg? Exception #"exhausted" (anonymize/identifiers {"id" -1}))))
    (is (= 1024 @calls))))

(deftest decimal-zero-replacements-must-not-shorten-integral-shape
  (doseq [[original expected] [[1000.0M "2000.0"] [1E+3M "2000"]]]
    (let [calls (atom 0)]
      (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                       (fn [_ _] (if (= 1 (swap! calls inc)) "0" "2"))}
        #(let [result (get (anonymize/identifiers {"id" original}) "id")]
           (is (== 2000M result))
           (is (= (.scale ^java.math.BigDecimal original) (.scale ^java.math.BigDecimal result)))
           (is (= expected (.toPlainString ^java.math.BigDecimal result)))))
      (is (= 2 @calls))))
  (let [calls (atom 0)]
    (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                     (fn [_ _] (swap! calls inc) "0")}
      #(is (thrown-with-msg? Exception #"exhausted" (anonymize/identifiers {"id" 1000.0M}))))
    (is (= 1024 @calls))))

(deftest incompatible-decimal-scales-fail-without-splitting-references
  (doseq [values [[0.0M 0E+3M] [0E+3M 0.0M]]]
    (let [calls (atom 0)]
      (is (apply = values))
      (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                       (fn [_ _] (swap! calls inc) "2")}
        #(is (thrown-with-msg? Exception #"Incompatible decimal identifier (shape|scale)"
                               (anonymize/identifiers {"ids" values}))))
      (is (= 1 @calls)))))

(deftest repeated-zero-decimals-share-one-replacement-and-preserve-scale
  (doseq [values [[0.0M 0.00M 0.000M] [0.000M 0.00M 0.0M]]]
    (let [calls (atom 0)]
      (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                       (fn [_ _] (swap! calls inc) "2")}
        #(let [result (get (anonymize/identifiers {"ids" values}) "ids")]
           (is (apply = result))
           (is (every? (fn [value] (== 2M value)) result))
           (is (= (mapv (fn [value] (.scale ^java.math.BigDecimal value)) values)
                  (mapv (fn [value] (.scale ^java.math.BigDecimal value)) result)))))
      (is (= 1 @calls)))))

(deftest compact-decimal-exponents-cannot-expand-without-bound
  (let [calls (atom 0)]
    (with-redefs-fn {#'clojure-libs.data.anonymize/random-decimal
                     (fn [_ _] (swap! calls inc) "2")}
      #(do
         (is (thrown-with-msg? Exception #"scale exceeds 1000"
                               (anonymize/identifiers {"id" (BigDecimal. "0E-100000000")})))
         (is (zero? @calls))
         (is (= 1000 (.scale ^BigDecimal (get (anonymize/identifiers {"id" 0E-1000M}) "id"))))))
    (is (= {"id" 1E-1001M} (anonymize/identifiers {"id" 1E-1001M})))
    (is (= {"value" 0E-1001M} (anonymize/identifiers {"value" 0E-1001M})))))
