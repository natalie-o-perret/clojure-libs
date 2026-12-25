(ns clojure-libs.api-docs.ui.scalar
  (:require [clojure-libs.api-docs.ui :as ui]))

(def default-js-url
  "https://cdn.jsdelivr.net/npm/@scalar/api-reference@1.53.0/dist/browser/standalone.js")

(defn handler
  "Create a Scalar Ring handler. :config accepts Scalar's JSON configuration keys.
  :sources selects multiple specs instead of :spec-url. Asset URLs may be self-hosted."
  ([] (handler {}))
  ([{:keys [spec-url sources theme config js-url nonce] :as options
     :or {spec-url "/openapi.json" theme "default" js-url default-js-url}}]
   (ui/safe-url spec-url)
   (doseq [source sources] (ui/safe-url (:url source)))
   (let [configuration (merge {:theme theme :agent {:disabled true} :mcp {:disabled true}}
                              (if (seq sources) {:sources sources} {:url spec-url}) config)]
     (ui/handler
      ;; The standalone bundle auto-mounts #api-reference before our configuration runs.
      (ui/page options "" "<div id=\"scalar-mount\"></div>" (ui/script-tag js-url nonce)
               (str "Scalar.createApiReference('#scalar-mount'," (ui/script-json configuration) ");"))))))
