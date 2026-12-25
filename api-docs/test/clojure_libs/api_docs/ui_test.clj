(ns clojure-libs.api-docs.ui-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure-libs.api-docs.ui :as ui]
            [clojure-libs.api-docs.ui.scalar :as scalar]
            [clojure-libs.api-docs.ui.swagger :as swagger])
  (:import [java.io InputStream]
           [java.security MessageDigest]
           [java.util Arrays]))

(defn read-bytes [response]
  (with-open [stream ^InputStream (:body response)] (.readAllBytes stream)))

(defn resource-bytes [resource]
  (with-open [stream (io/input-stream (io/resource (str "clojure_libs/api_docs/ui/" resource)))]
    (.readAllBytes stream)))

(defn sha256 [bytes]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest (MessageDigest/getInstance "SHA-256") bytes))))

(deftest pinned-assets-and-ui-options
  (let [scalar-handler (scalar/handler {:sources [{:url "/a.json" :title "A"} {:url "/b.json" :default true}]
                                        :theme "moon" :config {:layout "classic" :darkMode true}})
        swagger-handler (swagger/handler {:spec-url "/swagger.json" :config {:filter true :persistAuthorization true}})
        scalar-page (:body (scalar-handler {:request-method :get}))
        swagger-page (:body (swagger-handler {:request-method :get}))]
    (is (str/includes? scalar-page "src=\"/scalar.js\""))
    (is (not (str/includes? scalar-page "cdn.jsdelivr.net")))
    (is (str/includes? scalar-page "Scalar.createApiReference"))
    (is (str/includes? scalar-page "id=\"scalar-mount\""))
    (is (str/includes? scalar-page "createApiReference('#scalar-mount',"))
    (is (not (str/includes? scalar-page "id=\"api-reference\"")))
    (is (str/includes? scalar-page "\"theme\":\"moon\""))
    (is (str/includes? scalar-page "\"layout\":\"classic\""))
    (is (str/includes? scalar-page "\"sources\":"))
    (is (str/includes? scalar-page "\"disabled\":true"))
    (is (str/includes? scalar-page "\"withDefaultFonts\":false"))
    (is (str/includes? swagger-page "src=\"/swagger-ui-bundle.js\""))
    (is (str/includes? swagger-page "src=\"/swagger-ui-standalone-preset.js\""))
    (is (str/includes? swagger-page "href=\"/swagger-ui.css\""))
    (is (not (str/includes? swagger-page "cdn.jsdelivr.net")))
    (is (str/includes? swagger-page "\"validatorUrl\":null"))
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

(def asset-cases
  [[scalar/handler "/scalar.js" "scalar/scalar.min.js" "application/javascript; charset=utf-8" 3741551
    "e5cab69c3b20583a60fff3fd97eb3ae6b66fa8c0aa218ed36fb94163f2fbd66a"]
   [swagger/handler "/swagger-ui-bundle.js" "swagger/swagger-ui-bundle.min.js" "application/javascript; charset=utf-8" 1426050
    "c50b94bbc4f02394326fb7aed1f4fb693b3677f4b3d3344e0d6131808cbf281f"]
   [swagger/handler "/swagger-ui-standalone-preset.js" "swagger/swagger-ui-standalone-preset.min.js" "application/javascript; charset=utf-8" 230007
    "6c5a3338e69d84e7b05117b9ba7b141d24bd3fc102a9eb02e804d3b04dcec5a1"]
   [swagger/handler "/swagger-ui.css" "swagger/swagger-ui.min.css" "text/css; charset=utf-8" 152072
    "8f33d996025317049d4a9864f421eab2b2a247872f388026fa94c654913259e7"]])

(deftest exact-bundled-assets-and-http-caching
  (doseq [[make-handler path resource content-type length digest] asset-cases]
    (testing path
      (let [handler (make-handler)
            response (handler {:request-method :get :uri path :headers {}})
            bytes (read-bytes response)
            etag (get-in response [:headers "ETag"])]
        (is (= 200 (:status response)))
        (is (= length (alength bytes)))
        (is (= digest (sha256 bytes)))
        (is (Arrays/equals ^bytes bytes ^bytes (resource-bytes resource)))
        (is (= (str length) (get-in response [:headers "Content-Length"])))
        (is (= content-type (get-in response [:headers "Content-Type"])))
        (is (= "nosniff" (get-in response [:headers "X-Content-Type-Options"])))
        (is (= "public, max-age=0, must-revalidate" (get-in response [:headers "Cache-Control"])))
        (is (= (str "\"" digest "\"") etag))
        (let [head (handler {:request-method :head :uri path})]
          (is (= 200 (:status head)))
          (is (= (:headers response) (:headers head)))
          (is (nil? (:body head))))
        (doseq [method [:get :head]
                condition [etag (str "W/" etag) (str "\"other\", W/" etag) "*"]]
          (let [cached (handler {:request-method method :uri path :headers {"if-none-match" condition}})]
            (is (= 304 (:status cached))))
          (is (nil? (:body (handler {:request-method method :uri path :headers {"if-none-match" condition}})))))
        (let [stale (handler {:request-method :get :uri path :headers {"if-none-match" "\"stale\""}})]
          (is (= 200 (:status stale)))
          (is (= length (alength (read-bytes stale)))))
        (let [with-query (handler {:request-method :get :uri path :query-string "version=1"})]
          (is (= length (alength (read-bytes with-query)))))
        (is (= {:status 405 :headers {"Allow" "GET, HEAD"} :body nil}
               (handler {:request-method :post :uri path})))))))

(deftest page-and-unknown-paths
  (doseq [make-handler [scalar/handler swagger/handler]]
    (let [handler (make-handler)
          page (handler {:request-method :get :uri "/"})
          head (handler {:request-method :head :uri "/"})]
      (is (= "no-cache" (get-in page [:headers "Cache-Control"])))
      (is (= (:headers page) (:headers head)))
      (is (nil? (:body head)))
      (doseq [path ["/missing.js" "/missing.css" "/swagger-ui.css.map" "/scalar.js/extra"
                    "/../scalar.js" "/%2e%2e/scalar.js" "/docs" "/other/index.html"]]
        (let [response (handler {:request-method :get :uri path})]
          (is (= 404 (:status response)) path)
          (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
          (is (not (str/includes? (:body response) "<html"))))
        (is (nil? (:body (handler {:request-method :head :uri path})))))
      (is (= 404 (:status (handler {:request-method :post :uri "/missing.js"})))))))

(deftest application-subpath-mounts
  (doseq [make-handler [scalar/handler swagger/handler]]
    (let [handler (make-handler {:mount-path "/app/docs/" :spec-url "spec/openapi.json"
                                 :branding {:logo-url "logo.svg" :favicon-url "icons/favicon.svg"}})]
      (doseq [path ["/app/docs" "/app/docs/"]]
        (let [response (handler {:request-method :get :uri path})
              html (:body response)]
          (is (= 200 (:status response)))
          (is (str/includes? html "\"url\":\"/app/docs/spec/openapi.json\""))
          (is (str/includes? html "src=\"/app/docs/logo.svg\""))
          (is (str/includes? html "href=\"/app/docs/icons/favicon.svg\""))))
      (doseq [[factory path] (map #(take 2 %) asset-cases)
              :when (= make-handler factory)]
        (let [response (handler {:request-method :get :uri (str "/app/docs" path)})]
          (is (= 200 (:status response)))
          (is (pos? (alength (read-bytes response)))))
        (is (= 404 (:status (handler {:request-method :get :uri path})))))
      (is (= 404 (:status (handler {:request-method :get :uri "/app/docs/missing.js"})))))
    (let [html (:body ((make-handler {:mount-path "/app/docs" :config {:url "other/spec.json"}})
                       {:request-method :get :uri "/app/docs"}))]
      (is (str/includes? html "\"url\":\"/app/docs/other/spec.json\""))))
  (is (= {"urls" [{"url" "/docs/a.json"}] :sources [{:url "/docs/b.json"} {:content {:openapi "3.1.0"}}]}
         (ui/resolve-spec-urls "/docs" {"urls" [{"url" "a.json"}] :sources [{:url "b.json"} {:content {:openapi "3.1.0"}}]})))
  (doseq [path ["docs" "//example.com/docs" "/a/../docs" "/a/./docs" "/docs?x" "/docs#x" "/docs%2fother"]]
    (is (thrown? IllegalArgumentException (scalar/handler {:mount-path path})))))

(deftest remote-overrides-disable-corresponding-local-assets
  (let [handler (scalar/handler {:mount-path "/docs" :js-url scalar/default-js-url})
        html (:body (handler {:request-method :get :uri "/docs"}))]
    (is (str/includes? html scalar/default-js-url))
    (is (= 404 (:status (handler {:request-method :get :uri "/docs/scalar.js"})))))
  (let [handler (swagger/handler {:mount-path "/docs"
                                  :js-url (str swagger/asset-base "swagger-ui-bundle.js")
                                  :preset-url (str swagger/asset-base "swagger-ui-standalone-preset.js")
                                  :css-url (str swagger/asset-base "swagger-ui.css")})
        html (:body (handler {:request-method :get :uri "/docs/"}))]
    (is (str/includes? html swagger/asset-base))
    (doseq [path ["swagger-ui-bundle.js" "swagger-ui-standalone-preset.js" "swagger-ui.css"]]
      (is (= 404 (:status (handler {:request-method :get :uri (str "/docs/" path)}))))))
  (let [handler (swagger/handler {:mount-path "/docs" :js-url "assets/custom.js"})
        html (:body (handler {:request-method :get :uri "/docs"}))]
    (is (str/includes? html "src=\"/docs/assets/custom.js\""))
    (is (str/includes? html "href=\"/docs/swagger-ui.css\""))
    (is (= 404 (:status (handler {:request-method :get :uri "/docs/swagger-ui-bundle.js"})))))
  (doseq [make-handler [scalar/handler swagger/handler]]
    (let [handler (make-handler {:js-url "/static/custom.js"})]
      (is (= 404 (:status (handler {:request-method :get :uri "/static/custom.js"})))))))

(deftest attribution-is-shipped-and-served
  (doseq [make-handler [scalar/handler swagger/handler]
          path ["LICENSES/Scalar-MIT.txt" "LICENSES/Apache-2.0.txt" "NOTICE" "THIRD_PARTY_NOTICES.md"]]
    (let [response ((make-handler {:mount-path "/docs"}) {:request-method :get :uri (str "/docs/" path)})
          bytes (read-bytes response)]
      (is (= 200 (:status response)))
      (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
      (is (Arrays/equals ^bytes bytes ^bytes (resource-bytes path)))
      (is (pos? (alength bytes)))))
  (doseq [filename ["swagger-ui-bundle.js.LICENSE.txt" "swagger-ui-standalone-preset.js.LICENSE.txt"]]
    (let [response ((swagger/handler) {:request-method :get :uri (str "/" filename)})]
      (is (= 200 (:status response)))
      (is (Arrays/equals ^bytes (read-bytes response) ^bytes (resource-bytes (str "swagger/" filename)))))))

(deftest data-only-request-header-extension
  (let [attack "</script><script>alert('x')</script>"
        html (:body ((swagger/handler {:request-headers {"X-Client" attack "__proto__" "value"}})
                     {:request-method :get}))]
    (is (str/includes? html "config.requestInterceptor=function(request)"))
    (is (str/includes? html "Object.defineProperty(request.headers,key"))
    (is (str/includes? html "[\"__proto__\",\"value\"]"))
    (is (not (str/includes? html attack)))
    (is (str/includes? html "\\u003c/script\\u003e")))
  (doseq [headers [{"Bad Header" "x"} {"X-Header" "value\r\nInjected: yes"} {"X-Header" "null\u0000"}
                   {:X-Header "x"} {"X-Header" 42}]]
    (is (thrown? IllegalArgumentException (swagger/handler {:request-headers headers})))))

(deftest string-configuration-overrides-defaults-without-duplicate-json-keys
  (is (= {"theme" "moon" "withDefaultFonts" true}
         (ui/merge-config {:theme "default" :withDefaultFonts false}
                          {"theme" "moon" "withDefaultFonts" true})))
  (let [scalar-html (:body ((scalar/handler {:config {"withDefaultFonts" true}}) {:request-method :get}))
        swagger-html (:body ((swagger/handler {:config {"validatorUrl" "https://example.com/validator"}})
                             {:request-method :get}))]
    (is (str/includes? scalar-html "\"withDefaultFonts\":true"))
    (is (not (str/includes? scalar-html "\"withDefaultFonts\":false")))
    (is (str/includes? swagger-html "\"validatorUrl\":\"https://example.com/validator\""))
    (is (not (str/includes? swagger-html "\"validatorUrl\":null")))))
