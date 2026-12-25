(ns clojure-libs.api-docs.ui.scalar
  (:require [clojure-libs.api-docs.ui :as ui]))

(def default-js-url
  "Pinned CDN override retained for compatibility. The handler now serves its bundled asset by default."
  "https://cdn.jsdelivr.net/npm/@scalar/api-reference@1.53.0/dist/browser/standalone.js")

(def ^:private bundled-js
  (delay (ui/resource-asset "scalar/scalar.min.js" "application/javascript; charset=utf-8")))

(defn handler
  "Create a Scalar Ring handler. :config accepts Scalar's JSON configuration keys.
  :mount-path defaults to /. :sources replaces :spec-url. :js-url skips the bundled asset."
  ([] (handler {}))
  ([{:keys [spec-url sources theme config js-url nonce] :as options
     :or {spec-url "/openapi.json" theme "default"}}]
   (let [mount (ui/mount-path options)
         js-url (if (contains? options :js-url) (ui/resolve-url mount js-url) (ui/mounted-url mount "scalar.js"))
         configuration (ui/resolve-spec-urls
                        mount
                        (ui/merge-config {:theme theme :agent {:disabled true} :mcp {:disabled true}
                                          :withDefaultFonts false}
                                         (if (seq sources) {:sources sources} {:url spec-url}) config))
         assets (cond-> ui/attribution-assets
                  (not (contains? options :js-url)) (assoc "scalar.js" bundled-js))]
     (ui/handler
       ;; The standalone bundle auto-mounts #api-reference before our configuration runs.
      (ui/page options "" "<div id=\"scalar-mount\"></div>" (ui/script-tag js-url nonce)
               (str "Scalar.createApiReference('#scalar-mount'," (ui/script-json configuration) ");"))
      options assets))))
