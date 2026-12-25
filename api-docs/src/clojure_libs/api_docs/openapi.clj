(ns clojure-libs.api-docs.openapi
  "OpenAPI 3.1 documents and Ring routing from explicit Clojure data."
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.net URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.util.regex Pattern]))

(def bearer-auth {:type "http" :scheme "bearer" :bearerFormat "JWT"})
(def basic-auth {:type "http" :scheme "basic"})
(defn api-key-header [name] {:type "apiKey" :in "header" :name name})
(defn api-key-query [name] {:type "apiKey" :in "query" :name name})

(defn http-error [status code message]
  (when-not (and (integer? status) (<= 400 status 599))
    (throw (IllegalArgumentException. "HTTP error status must be between 400 and 599")))
  (ex-info message {::http-error true :status status :code code}))

(defn not-found [message] (http-error 404 "not_found" message))
(defn bad-request [message] (http-error 400 "bad_request" message))
(defn unauthorized [message] (http-error 401 "unauthorized" message))

(def error-schema
  {:type "object" :properties {:code {:type "string"} :message {:type "string"}}
   :required ["code" "message"]})

(defn- json-response [status body]
  {:status status :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (json/write-str body)})

(defn- error-response [status code message]
  (json-response status {:code code :message message}))

(defn- method-key [method]
  (when-not (or (string? method) (keyword? method))
    (throw (IllegalArgumentException. "HTTP method must be a string or keyword")))
  (keyword (str/lower-case (name method))))

(defn- location [parameter] (some-> (:in parameter) name str/lower-case))
(defn- body-method? [route] (contains? #{:post :put :patch} (method-key (:method route))))
(defn- no-content? [route] (or (:no-content? route) (= :delete (method-key (:method route)))))
(defn- success-status [route]
  (if (no-content? route) 204 (or (:status route) (if (= :post (method-key (:method route))) 201 200))))

(defn- operation [route]
  (let [status (success-status route)
        success (if (= 204 status)
                  {:description "No content"}
                  {:description "Success" :content {"application/json" {:schema (or (:output route) {})}}})
        parameters (mapv (fn [parameter]
                           (cond-> (-> (dissoc parameter :key :decode)
                                       (assoc :in (location parameter)
                                              :required (boolean (or (= "path" (location parameter))
                                                                     (:required parameter)))))
                             (not (or (contains? parameter :schema) (contains? parameter :content)))
                             (assoc :schema {:type "string"})))
                         (:parameters route))]
    (cond-> (assoc (select-keys route [:summary :description :tags :operationId :security :deprecated
                                       :externalDocs :servers])
                   :responses (merge {(str status) success
                                      "default" {:description "Error"
                                                 :content {"application/json" {:schema error-schema}}}}
                                     (:responses route)))
      (seq parameters) (assoc :parameters parameters)
      (and (body-method? route) (:request-body route))
      (assoc :requestBody {:required (get-in route [:request-body :required] true)
                           :content {"application/json" {:schema (get-in route [:request-body :schema] {})}}}))))

(defn- path-template [path]
  (when-not (and (string? path) (str/starts-with? path "/")
                 (not (re-find #"[?#]" path)))
    (throw (IllegalArgumentException. "Route paths must start with / and contain no query or fragment")))
  (let [parts (str/split path #"/" -1)
        variables (keep #(second (re-matches #"\{([^{}\/]+)\}" %)) parts)]
    (when (or (not= (count variables) (count (set variables)))
              (some #(and (re-find #"[{}]" %) (not (re-matches #"\{([^{}\/]+)\}" %))) parts))
      (throw (IllegalArgumentException. "Path variables must be unique whole segments")))
    {:variables (vec variables)
     :precedence (mapv #(if (str/starts-with? % "{") 1 0) parts)
     :pattern (re-pattern (str "^" (str/join "/" (map #(if (str/starts-with? % "{")
                                                         "([^/]+)" (Pattern/quote %)) parts)) "$"))}))

(defn- prepare-routes [routes runtime?]
  (let [prepared
        (mapv
         (fn [route]
           (let [method (method-key (:method route))
                 template (path-template (:path route))
                 parameters (:parameters route)
                 path-parameters (filter #(= "path" (location %)) parameters)]
             (when-not (contains? #{:get :post :put :patch :delete :head :options :trace} method)
               (throw (IllegalArgumentException. "Unsupported HTTP method")))
             (when (and (contains? #{:get :head} method) (= (:path route) "/openapi.json"))
               (throw (IllegalArgumentException. "GET and HEAD /openapi.json are reserved")))
             (when-not (= (set (:variables template)) (set (map :name path-parameters)))
               (throw (IllegalArgumentException. "Every path variable needs a path parameter definition")))
             (when-not (= (count parameters) (count (set (map (juxt location :name) parameters))))
               (throw (IllegalArgumentException. "Duplicate parameter")))
             (doseq [parameter parameters]
               (when-not (and (string? (:name parameter)) (not (str/blank? (:name parameter)))
                              (contains? #{"path" "query" "header"} (location parameter)))
                 (throw (IllegalArgumentException. "Parameters need a name and path, query, or header location"))))
             (when (and runtime? (not (ifn? (:handler route))))
               (throw (IllegalArgumentException. "Each runtime route needs a handler function")))
             (when-not (and (integer? (success-status route)) (<= 200 (success-status route) 299))
               (throw (IllegalArgumentException. "Success status must be between 200 and 299")))
             (merge route template {:method method})))
         routes)]
    (when-not (= (count prepared)
                 (count (set (map (fn [route] [(:method route) (str (:pattern route))]) prepared))))
      (throw (IllegalArgumentException. "Duplicate route pattern for the same method")))
    (sort-by :precedence prepared)))

(defn document
  "Generate an OpenAPI 3.1 map. Schemas and metadata are supplied explicitly, not inferred."
  [{:keys [info routes] :as definition}]
  (when-not (and (string? (:title info)) (string? (:version info)))
    (throw (IllegalArgumentException. "API info needs string title and version")))
  (assoc (select-keys definition [:info :servers :tags :components :security :externalDocs])
         :openapi "3.1.0"
         :paths (reduce (fn [paths route]
                          (assoc-in paths [(:path route) (:method route)] (operation route)))
                        (sorted-map) (prepare-routes routes false))))

(defn openapi
  "Serialise a definition as OpenAPI JSON."
  [definition]
  (json/write-str (document definition)))

(defn- invalid! [message] (throw (http-error 400 "invalid_input" message)))

(defn- decode-url [text path?]
  (try
    (URLDecoder/decode ^String (if path? (str/replace text "+" "%2B") text)
                       StandardCharsets/UTF_8)
    (catch IllegalArgumentException _ (invalid! "Invalid URL encoding"))))

(defn- query-values [query-string]
  (reduce (fn [values entry]
            (let [[key value] (str/split entry #"=" 2)]
              (update values (decode-url key false) (fnil conj []) (decode-url (or value "") false))))
          {} (if (str/blank? query-string) [] (str/split query-string #"&"))))

(defn- decode-value [parameter values]
  (try
    (let [value (first values)
          declared-type (get-in parameter [:schema :type])
          type (if (sequential? declared-type)
                 (first (remove #{"null"} (map name declared-type)))
                 (some-> declared-type name))]
      (if-let [decode (:decode parameter)]
        (decode value)
        (case type
          "integer" (Long/parseLong value)
          "number" (let [number (Double/parseDouble value)]
                     (if (Double/isFinite number) number (invalid! "Expected a finite number")))
          "boolean" (case value "true" true "false" false (invalid! "Expected true or false"))
          "array" (mapv #(decode-value {:schema (get-in parameter [:schema :items])} [%]) values)
          value)))
    (catch Exception _
      (invalid! (str "Invalid " (location parameter) " parameter " (:name parameter))))))

(defn- json-content-type? [content-type]
  (boolean (and content-type
                (re-matches #"application/(?:json|[a-z0-9!#$&^_.+-]+\+json)"
                            (-> content-type (str/split #";" 2) first str/trim str/lower-case)))))

(defn- decode-body [request route]
  (when (and (body-method? route) (:request-body route))
    (let [raw (when-let [body (:body request)] (if (string? body) body (slurp body)))
          required? (get-in route [:request-body :required] true)]
      (cond
        (str/blank? raw) (when required? (invalid! "Request body is required"))
        (not (json-content-type? (get-in request [:headers "content-type"])))
        (throw (http-error 415 "unsupported_media_type" "Expected a JSON content type"))
        :else (try
                (let [body (json/read-str raw :key-fn keyword :bigdec true :extra-data-fn
                                          (fn [& _] (invalid! "Multiple JSON values are not allowed")))]
                  (when (and required? (nil? body)) (invalid! "Request body is required"))
                  {:key (get-in route [:request-body :key] :body) :value body})
                (catch Exception _ (invalid! "Invalid JSON body")))))))

(defn- decode-input [request route path-values]
  (let [query (query-values (:query-string request))
        body (decode-body request route)
        input
        (reduce
         (fn [input parameter]
           (let [in (location parameter)
                 param-name (:name parameter)
                 values (case in
                          "path" (when-let [value (get path-values param-name)] [(decode-url value true)])
                          "query" (get query param-name)
                          "header" (when-let [value (get-in request [:headers (str/lower-case param-name)])]
                                     (if (sequential? value) value [value])))
                 required? (or (= "path" in) (:required parameter))]
             (when (and required? (nil? values))
               (invalid! (str "Required " in " parameter " param-name " is missing")))
             (if (some? values)
               (assoc input (get parameter :key (keyword param-name)) (decode-value parameter values))
               input)))
         (if body {(:key body) (:value body)} {}) (:parameters route))]
    (when-let [validate (:validate route)]
      (when-let [error (validate input)]
        (invalid! (if (instance? Throwable error) (.getMessage ^Throwable error) (str error)))))
    input))

(defn- matches [route uri]
  (when-let [match (re-matches (:pattern route) uri)]
    (zipmap (:variables route) (if (string? match) [] (rest match)))))

(defn router
  "Compile a Ring handler. Handlers receive [request decoded-input] and return JSON data.
  :validate returns nil when valid, otherwise a public error message or Throwable.
  Schema constraints are documentation only. Security metadata does not authenticate."
  [{:keys [routes] :as definition}]
  (let [spec (openapi definition)
        prepared (prepare-routes routes true)]
    (fn [request]
      (let [method (method-key (:request-method request))
            head? (= method :head)
            response
            (try
              (if (and (= "/openapi.json" (:uri request)) (contains? #{:get :head} method))
                {:status 200 :headers {"Content-Type" "application/json; charset=utf-8"} :body spec}
                (let [matching (keep (fn [route]
                                       (when-let [values (matches route (:uri request))] [route values])) prepared)
                      [route values] (or (first (filter #(= method (:method (first %))) matching))
                                         (when head? (first (filter #(= :get (:method (first %))) matching))))]
                  (if route
                    (let [input (decode-input request route values)
                          output ((:handler route) request input)
                          status (success-status route)]
                      (if (= 204 status)
                        {:status 204 :headers {} :body nil}
                        (if (nil? output)
                          (error-response 500 "internal_error" "internal server error")
                          (json-response status output))))
                    (if (or (seq matching) (= "/openapi.json" (:uri request)))
                      (let [methods (cond-> (set (map #(get-in % [0 :method]) matching))
                                      (= "/openapi.json" (:uri request)) (conj :get)
                                      (or (= "/openapi.json" (:uri request))
                                          (some #(= :get (get-in % [0 :method])) matching)) (conj :head))]
                        (assoc-in (error-response 405 "method_not_allowed" "method not allowed")
                                  [:headers "Allow"] (str/join ", " (sort (map #(str/upper-case (name %)) methods)))))
                      (error-response 404 "not_found" "resource not found")))))
              (catch Exception error
                (if (::http-error (ex-data error))
                  (error-response (:status (ex-data error)) (:code (ex-data error)) (.getMessage error))
                  (error-response 500 "internal_error" "internal server error"))))]
        (if head? (assoc response :body nil) response)))))
