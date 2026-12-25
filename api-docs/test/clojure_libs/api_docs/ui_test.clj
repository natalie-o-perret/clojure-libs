(ns clojure-libs.api-docs.ui-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure-libs.api-docs.ui :as ui]
            [clojure-libs.api-docs.ui.scalar :as scalar]
            [clojure-libs.api-docs.ui.swagger :as swagger]))

(deftest pinned-assets-and-ui-options
  (let [scalar-handler (scalar/handler {:sources [{:url "/a.json" :title "A"} {:url "/b.json" :default true}]
                                        :theme "moon" :config {:layout "classic" :darkMode true}})
        swagger-handler (swagger/handler {:spec-url "/swagger.json" :config {:filter true :persistAuthorization true}})
        scalar-page (:body (scalar-handler {:request-method :get}))
        swagger-page (:body (swagger-handler {:request-method :get}))]
    (is (str/includes? scalar-page "@scalar/api-reference@1.53.0/"))
    (is (str/includes? scalar-page "Scalar.createApiReference"))
    (is (str/includes? scalar-page "id=\"scalar-mount\""))
    (is (str/includes? scalar-page "createApiReference('#scalar-mount',"))
    (is (not (str/includes? scalar-page "id=\"api-reference\"")))
    (is (str/includes? scalar-page "\"theme\":\"moon\""))
    (is (str/includes? scalar-page "\"layout\":\"classic\""))
    (is (str/includes? scalar-page "\"sources\":"))
    (is (str/includes? scalar-page "\"disabled\":true"))
    (is (str/includes? swagger-page "swagger-ui-dist@5.19.0/"))
    (is (str/includes? swagger-page "SwaggerUIBundle(config)"))
    (is (str/includes? swagger-page "\"url\":\"/swagger.json\""))
    (is (str/includes? swagger-page "\"persistAuthorization\":true"))
    (doseq [handler [scalar-handler swagger-handler]]
      (is (= "text/html; charset=utf-8" (get-in (handler {:request-method :get}) [:headers "Content-Type"])))
      (is (= 200 (:status (handler {:request-method :head}))))
      (is (nil? (:body (handler {:request-method :head}))))
      (is (= {:status 405 :headers {"Allow" "GET, HEAD"} :body nil} (handler {:request-method :post}))))))

(deftest html-and-script-injection
  (let [attack "</script><script>alert('x')</script><img src=x onerror=alert(1)>\"&\u2028\u2029"
        escaped (ui/script-json {:value attack})]
    (is (= {:value attack} (json/read-str escaped :key-fn keyword)))
    (is (not (str/includes? escaped "<")))
    (is (not (str/includes? escaped "&")))
    (is (str/includes? escaped "\\u2028"))
    (is (str/includes? escaped "\\u2029"))
    (doseq [make-handler [scalar/handler swagger/handler]]
      (let [handler (make-handler {:title attack :env-badge attack :nonce "\" onload=\"evil"
                                   :branding {:title attack :subtitle attack :logo-url "/logo.svg"
                                              :logo-alt attack :favicon-url "/favicon.svg" :favicon-type attack}
                                   :config {:customCss attack :nested {:value attack}}})
            page (:body (handler {:request-method :get}))]
        (is (not (str/includes? page attack)))
        (is (not (str/includes? page "<script>alert")))
        (is (not (str/includes? page "<img src=x")))
        (is (str/includes? page "&lt;/script&gt;"))
        (is (str/includes? page "nonce=\"&quot; onload=&quot;evil\""))
        (is (str/includes? page "\\u003c/script\\u003e"))))))

(deftest reject-executable-asset-and-branding-urls
  (doseq [url ["javascript:alert(1)" "JaVaScRiPt:alert(1)" "data:text/html,evil" "file:///etc/passwd"
               "//example.com/x.js" " javascript:evil" "java\nscript:evil" "\\\\example.com\\evil"]]
    (is (thrown? IllegalArgumentException (ui/safe-url url)))
    (is (thrown? IllegalArgumentException (scalar/handler {:js-url url})))
    (is (thrown? IllegalArgumentException (swagger/handler {:css-url url})))
    (is (thrown? IllegalArgumentException (scalar/handler {:branding {:logo-url url}}))))
  (is (= "https://example.com/a?x=1&amp;y=2" (ui/safe-url "https://example.com/a?x=1&y=2")))
  (is (= "/assets/bundle.js" (ui/safe-url "/assets/bundle.js")))
  (is (= "assets/bundle.js" (ui/safe-url "assets/bundle.js"))))

(deftest self-hosted-assets
  (let [scalar-page (:body ((scalar/handler {:js-url "/docs/scalar.js" :spec-url "/docs/spec.json"})
                            {:request-method :get}))
        swagger-page (:body ((swagger/handler {:js-url "/docs/bundle.js" :preset-url "/docs/preset.js"
                                               :css-url "/docs/ui.css"}) {:request-method :get}))]
    (is (not (str/includes? scalar-page "cdn.jsdelivr.net")))
    (is (not (str/includes? swagger-page "cdn.jsdelivr.net")))
    (is (str/includes? scalar-page "src=\"/docs/scalar.js\""))
    (is (str/includes? swagger-page "href=\"/docs/ui.css\""))))
