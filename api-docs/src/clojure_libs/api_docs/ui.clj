(ns clojure-libs.api-docs.ui
  "Shared HTML rendering and classpath assets. No raw HTML or JavaScript options."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream]
           [java.net URI]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(defn escape-html [value]
  (str/escape (str value) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;" \' "&#39;"}))

(defn script-json
  "JSON safe inside an HTML script element, including closing tags and JS line separators."
  [value]
  (str/escape (json/write-str value :escape-slash false) {\< "\\u003c" \> "\\u003e" \& "\\u0026"
                                                          \u2028 "\\u2028" \u2029 "\\u2029"}))

(defn safe-url
  "Accept http(s) or relative URLs, never browser-executable schemes or protocol-relative URLs."
  [url]
  (when-not (and (string? url) (not (str/blank? url))
                 (not (re-find #"[\x00-\x20\x7f\\]" url))
                 (not (str/starts-with? url "//"))
                 (let [uri (URI. url)]
                   (or (nil? (.getScheme uri))
                       (contains? #{"http" "https"} (str/lower-case (.getScheme uri))))))
    (throw (IllegalArgumentException. "Expected an http(s) or relative URL")))
  (escape-html url))

(defn mount-path
  "Validate the application path where a docs handler is mounted."
  [{:keys [mount-path] :or {mount-path "/"}}]
  (safe-url mount-path)
  (when-not (and (str/starts-with? mount-path "/")
                 (not (re-find #"[?#%]" mount-path))
                 (not-any? #{"." ".."} (str/split mount-path #"/")))
    (throw (IllegalArgumentException. "Mount path must be an absolute URL path without dot segments")))
  (let [path (str/replace mount-path #"/+$" "")]
    (if (empty? path) "/" path)))

(defn mounted-url [mount filename]
  (str (when-not (= mount "/") mount) "/" filename))

(defn resolve-url
  "Resolve relative page URLs against the mount directory, including its non-slash page URL."
  [mount url]
  (safe-url url)
  (str (.resolve (URI. (mounted-url mount "")) (URI. url))))

(defn merge-config
  "Merge UI options by their JSON key, so string keys override keyword defaults too."
  [& configurations]
  (apply merge (map #(into {} (map (fn [[key value]] [(if (keyword? key) (name key) key) value])) %)
                    configurations)))

(defn resolve-spec-urls
  "Resolve single and multiple spec URLs, accepting keyword or string configuration keys."
  [mount configuration]
  (let [configuration (reduce (fn [config key]
                                (if-let [url (get config key)]
                                  (assoc config key (resolve-url mount url))
                                  config))
                              configuration [:url "url"])]
    (reduce (fn [config key]
              (if (contains? config key)
                (update config key #(mapv (partial resolve-spec-urls mount) %))
                config))
            configuration [:sources "sources" :urls "urls"])))

(defn script-tag [url nonce]
  (str "<script src=\"" (safe-url url) "\""
       (when nonce (str " nonce=\"" (escape-html nonce) "\"")) "></script>"))

(defn- branding-html [{:keys [logo-url logo-alt title subtitle]} env-badge]
  (when (or logo-url title subtitle env-badge)
    (str "<header>"
         (when logo-url (str "<img height=\"40\" src=\"" (safe-url logo-url)
                             "\" alt=\"" (escape-html (or logo-alt "")) "\">"))
         (when title (str "<strong>" (escape-html title) "</strong>"))
         (when subtitle (str "<span>" (escape-html subtitle) "</span>"))
         (when env-badge (str "<small>" (escape-html env-badge) "</small>"))
         "</header>")))

(defn page
  "Wrap generated UI markup. Branding is plain text. CSS and scripts are caller-generated."
  [{:keys [title branding env-badge dark-mode? nonce] :as options} styles markup scripts initialise]
  (let [mount (mount-path options)
        branding (reduce (fn [branding key]
                           (if-let [url (get branding key)]
                             (assoc branding key (resolve-url mount url))
                             branding))
                         branding [:logo-url :favicon-url])]
    (str "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
         "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
         "<title>" (escape-html (or title "API documentation")) "</title>"
         (when-let [favicon (:favicon-url branding)]
           (str "<link rel=\"icon\" href=\"" (safe-url favicon) "\" type=\""
                (escape-html (get branding :favicon-type "image/svg+xml")) "\">"))
         styles "</head><body" (when dark-mode? " style=\"background:#161616;color:#eee\"") ">"
         (branding-html branding env-badge) markup scripts
         "<script" (when nonce (str " nonce=\"" (escape-html nonce) "\"")) ">"
         initialise "</script></body></html>")))

(defn resource-asset
  "Read a bundled asset once, retaining exact bytes and a strong content ETag."
  [resource content-type]
  (let [url (or (io/resource (str "clojure_libs/api_docs/ui/" resource))
                (throw (IllegalStateException. (str "Missing UI resource " resource))))
        bytes (with-open [stream (io/input-stream url)] (.readAllBytes stream))
        digest (.digest (MessageDigest/getInstance "SHA-256") bytes)]
    {:bytes bytes
     :headers {"Content-Type" content-type
               "Content-Length" (str (alength bytes))
               "ETag" (str "\"" (apply str (map #(format "%02x" (bit-and % 255)) digest)) "\"")
               ;; Paths are unversioned, so revalidate rather than caching an old bundle forever.
               "Cache-Control" "public, max-age=0, must-revalidate"
               "X-Content-Type-Options" "nosniff"}}))

(def attribution-assets
  {"LICENSES/Scalar-MIT.txt" (delay (resource-asset "LICENSES/Scalar-MIT.txt" "text/plain; charset=utf-8"))
   "LICENSES/Apache-2.0.txt" (delay (resource-asset "LICENSES/Apache-2.0.txt" "text/plain; charset=utf-8"))
   "NOTICE" (delay (resource-asset "NOTICE" "text/plain; charset=utf-8"))
   "THIRD_PARTY_NOTICES.md" (delay (resource-asset "THIRD_PARTY_NOTICES.md" "text/plain; charset=utf-8"))})

(defn- not-modified? [request etag]
  (some #(or (= "*" %) (= etag (str/replace % #"^W/" "")))
        (map str/trim (str/split (get-in request [:headers "if-none-match"] "") #","))))

(defn handler
  "Serve a docs page and exact classpath asset routes under :mount-path, default /.
  Asset values are maps from resource-asset or delays. Unknown paths never serve the page."
  ([html] (handler html {} {}))
  ([html options assets]
   (let [mount (mount-path options)
         paths (set [mount (mounted-url mount "")])
         assets (into {} (map (fn [[filename asset]] [(mounted-url mount filename) (force asset)])) assets)
         headers {"Content-Type" "text/html; charset=utf-8"
                  "Content-Length" (str (alength (.getBytes ^String html StandardCharsets/UTF_8)))
                  "Cache-Control" "no-cache"
                  "X-Content-Type-Options" "nosniff"}]
     (fn [request]
       (let [path (or (:uri request) "/")
             asset (get assets path)
             page? (contains? paths path)
             head? (= :head (:request-method request))]
         (cond
           (not (or asset page?))
           {:status 404 :headers {"Content-Type" "text/plain; charset=utf-8"
                                  "X-Content-Type-Options" "nosniff"}
            :body (when-not head? "Not found")}

           (not (contains? #{:get :head} (:request-method request)))
           {:status 405 :headers {"Allow" "GET, HEAD"} :body nil}

           page? {:status 200 :headers headers :body (when-not head? html)}

           (not-modified? request (get-in asset [:headers "ETag"]))
           {:status 304 :headers (:headers asset) :body nil}

           :else {:status 200 :headers (:headers asset)
                  :body (when-not head? (ByteArrayInputStream. ^bytes (:bytes asset)))}))))))
