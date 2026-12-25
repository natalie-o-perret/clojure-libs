(ns clojure-libs.api-docs.ui.swagger
  (:require [clojure-libs.api-docs.ui :as ui]))

(def asset-base "https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.19.0/")

(def ^:private bundled-assets
  {"swagger-ui-bundle.js" (delay (ui/resource-asset "swagger/swagger-ui-bundle.min.js" "application/javascript; charset=utf-8"))
   "swagger-ui-standalone-preset.js" (delay (ui/resource-asset "swagger/swagger-ui-standalone-preset.min.js" "application/javascript; charset=utf-8"))
   "swagger-ui.css" (delay (ui/resource-asset "swagger/swagger-ui.min.css" "text/css; charset=utf-8"))
   "swagger-ui-bundle.js.LICENSE.txt" (delay (ui/resource-asset "swagger/swagger-ui-bundle.js.LICENSE.txt" "text/plain; charset=utf-8"))
   "swagger-ui-standalone-preset.js.LICENSE.txt" (delay (ui/resource-asset "swagger/swagger-ui-standalone-preset.js.LICENSE.txt" "text/plain; charset=utf-8"))})

(defn- request-headers-script [headers]
  (doseq [[header value] headers]
    (when-not (and (string? header) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" header)
                   (string? value) (not (re-find #"[\x00-\x08\x0a-\x1f\x7f]" value)))
      (throw (IllegalArgumentException. "Request headers need HTTP token names and valid string field values"))))
  (when (seq headers)
    (str "config.requestInterceptor=function(request){request.headers=request.headers||{};"
         "for(const [key,value] of " (ui/script-json (vec headers)) "){"
         "Object.defineProperty(request.headers,key,{value,writable:true,enumerable:true,configurable:true});}"
         "return request;};")))

(defn handler
  "Create a Swagger UI Ring handler. :config accepts JSON Swagger UI options.
  :mount-path defaults to /. URL overrides skip their corresponding bundled assets.
  :request-headers injects fixed header data, without accepting executable JavaScript."
  ([] (handler {}))
  ([{:keys [spec-url config nonce request-headers] :as options
     :or {spec-url "/openapi.json"}}]
   (let [mount (ui/mount-path options)
         urls (into {} (map (fn [[option filename]]
                              [option (if (contains? options option)
                                        (ui/resolve-url mount (get options option))
                                        (ui/mounted-url mount filename))]))
                    {:js-url "swagger-ui-bundle.js" :preset-url "swagger-ui-standalone-preset.js" :css-url "swagger-ui.css"})
         assets (merge ui/attribution-assets
                       (cond-> bundled-assets
                         (contains? options :js-url) (dissoc "swagger-ui-bundle.js")
                         (contains? options :preset-url) (dissoc "swagger-ui-standalone-preset.js")
                         (contains? options :css-url) (dissoc "swagger-ui.css")))
         configuration (ui/resolve-spec-urls
                        mount
                        (ui/merge-config {:url spec-url :deepLinking true
                                          :layout "StandaloneLayout" :validatorUrl nil} config))]
     (ui/handler
      (ui/page options
               (str "<link rel=\"stylesheet\" href=\"" (ui/safe-url (:css-url urls)) "\">")
               "<div id=\"swagger-ui\"></div>"
               (str (ui/script-tag (:js-url urls) nonce) (ui/script-tag (:preset-url urls) nonce))
               (str "const config=" (ui/script-json configuration) ";"
                    "config.dom_id='#swagger-ui';"
                    "config.presets=[SwaggerUIBundle.presets.apis,SwaggerUIStandalonePreset];"
                    (request-headers-script request-headers)
                    "window.ui=SwaggerUIBundle(config);"))
      options assets))))
