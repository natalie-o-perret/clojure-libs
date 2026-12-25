(ns clojure-libs.api-docs.ui
  "Shared HTML rendering for CDN-backed documentation pages. No raw HTML or JavaScript options."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URI]))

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
  [{:keys [title branding env-badge dark-mode? nonce]} styles markup scripts initialise]
  (str "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
       "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
       "<title>" (escape-html (or title "API documentation")) "</title>"
       (when-let [favicon (:favicon-url branding)]
         (str "<link rel=\"icon\" href=\"" (safe-url favicon) "\" type=\""
              (escape-html (get branding :favicon-type "image/svg+xml")) "\">"))
       styles "</head><body" (when dark-mode? " style=\"background:#161616;color:#eee\"") ">"
       (branding-html branding env-badge) markup scripts
       "<script" (when nonce (str " nonce=\"" (escape-html nonce) "\"")) ">"
       initialise "</script></body></html>"))

(defn handler
  "Return a Ring handler for pre-rendered HTML. Supports GET and HEAD."
  [html]
  (fn [request]
    (if (contains? #{:get :head} (:request-method request))
      {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"
                             "X-Content-Type-Options" "nosniff"}
       :body (when (= :get (:request-method request)) html)}
      {:status 405 :headers {"Allow" "GET, HEAD"} :body nil})))
