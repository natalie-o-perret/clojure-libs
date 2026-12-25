(ns clojure-libs.api-docs.ui.swagger
  (:require [clojure-libs.api-docs.ui :as ui]))

(def asset-base "https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.19.0/")

(defn handler
  "Create a Swagger UI Ring handler. :config accepts JSON Swagger UI options.
  Override :js-url, :preset-url, and :css-url for self-hosted assets."
  ([] (handler {}))
  ([{:keys [spec-url config js-url preset-url css-url nonce] :as options
     :or {spec-url "/openapi.json" js-url (str asset-base "swagger-ui-bundle.js")
          preset-url (str asset-base "swagger-ui-standalone-preset.js")
          css-url (str asset-base "swagger-ui.css")}}]
   (ui/safe-url spec-url)
   (let [configuration (merge {:url spec-url :deepLinking true :layout "StandaloneLayout"} config)]
     (ui/handler
      (ui/page options
               (str "<link rel=\"stylesheet\" href=\"" (ui/safe-url css-url) "\">")
               "<div id=\"swagger-ui\"></div>"
               (str (ui/script-tag js-url nonce) (ui/script-tag preset-url nonce))
               (str "const config=" (ui/script-json configuration) ";"
                    "config.dom_id='#swagger-ui';"
                    "config.presets=[SwaggerUIBundle.presets.apis,SwaggerUIStandalonePreset];"
                    "window.ui=SwaggerUIBundle(config);"))))))
