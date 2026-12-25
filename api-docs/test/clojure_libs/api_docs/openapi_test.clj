(ns clojure-libs.api-docs.openapi-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure-libs.api-docs.cli :as cli]
            [clojure-libs.api-docs.openapi :as api])
  (:import [java.io ByteArrayInputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]))

(def info {:title "Tasks" :version "1.0"})
(def task {:type "object" :properties {:id {:type "integer" :readOnly true}
                                       :title {:type "string" :minLength 1 :maxLength 200}}
           :required ["id" "title"]})

(defn request
  ([method uri] (request method uri nil))
  ([method uri body]
   {:request-method method :uri uri :headers {"content-type" "application/json"}
    :body (when body (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8)))}))

(defn response-body [response]
  (json/read-str (:body response) :key-fn keyword))

(def definition
  {:info info
   :servers [{:url "https://example.com" :description "Production"}]
   :tags [{:name "tasks" :description "Task operations"}]
   :components {:schemas {:Task task}
                :securitySchemes {:Bearer api/bearer-auth :Basic api/basic-auth
                                  :Header (api/api-key-header "X-Key")
                                  :Query (api/api-key-query "key")}}
   :routes [{:method :get :path "/tasks/{id}"
             :parameters [{:name "id" :in :path :schema {:type "integer"}}
                          {:name "notify" :in :query :schema {:type "boolean"}}
                          {:name "scale" :in :query :schema {:type "number"}}
                          {:name "tags" :in :query :schema {:type "array" :items {:type "string"}}}]
             :output {:$ref "#/components/schemas/Task"}
             :summary "Find a task" :description "By id" :tags ["tasks"] :operationId "getTask"
             :security [{:Bearer []}] :deprecated true :responses {"404" {:description "Missing"}}
             :handler (fn [_ input] input)}
            {:method :get :path "/tasks/current" :handler (fn [_ _] {:id "current"})}
            {:method :post :path "/tasks"
             :parameters [{:name "X-Trace" :in :header :key :trace :required true :schema {:type "string"}}]
             :request-body {:schema task}
             :output task
             :handler (fn [_ input] input)}
            {:method :delete :path "/tasks/{id}"
             :parameters [{:name "id" :in :path :schema {:type "integer"}}]
             :handler (fn [_ _] nil)}]})

(deftest openapi-document
  (let [document (api/document definition)
        operation (get-in document [:paths "/tasks/{id}" :get])
        body (get-in document [:paths "/tasks" :post :requestBody])]
    (is (= "3.1.0" (:openapi document)))
    (is (= info (:info document)))
    (is (= (:components definition) (:components document)))
    (is (= (:servers definition) (:servers document)))
    (is (= (:tags definition) (:tags document)))
    (is (= (select-keys (first (:routes definition)) [:summary :description :tags :operationId :security :deprecated])
           (select-keys operation [:summary :description :tags :operationId :security :deprecated])))
    (is (= {:name "id" :in "path" :required true :schema {:type "integer"}}
           (first (:parameters operation))))
    (is (= {:required true :content {"application/json" {:schema task}}} body))
    (is (= {:$ref "#/components/schemas/Task"}
           (get-in operation [:responses "200" :content "application/json" :schema])))
    (is (= {:description "Missing"} (get-in operation [:responses "404"])))
    (is (= {:description "No content"} (get-in document [:paths "/tasks/{id}" :delete :responses "204"])))
    (is (not (str/includes? (api/openapi definition) "handler")))
    (is (= "3.1.0" (:openapi (json/read-str (api/openapi definition) :key-fn keyword))))))

(deftest path-query-header-and-body-decoding
  (let [handler (api/router definition)
        get-response (handler (assoc (request :get "/tasks/42") :query-string "notify=true&scale=1.5&tags=a&tags=b"))
        post-response (handler (assoc-in (request :post "/tasks" "{\"title\":\"Make tea\"}")
                                         [:headers "x-trace"] "trace-1"))]
    (is (= 200 (:status get-response)))
    (is (= {:id 42 :notify true :scale 1.5 :tags ["a" "b"]} (response-body get-response)))
    (is (= 201 (:status post-response)))
    (is (= {:body {:title "Make tea"} :trace "trace-1"} (response-body post-response)))
    (is (= "application/json; charset=utf-8" (get-in post-response [:headers "Content-Type"])))
    (is (= {:id "current"} (response-body (handler (request :get "/tasks/current")))))
    (is (= {:status 204 :headers {} :body nil} (handler (request :delete "/tasks/42"))))
    (is (= {:id 42} (response-body (handler (request :get "/tasks/42" "not json")))))
    (is (= 400 (:status (handler (request :get "/tasks/not-an-integer")))))
    (doseq [query ["notify=maybe" "scale=nan" "scale=NaN" "scale=Infinity" "scale=1e9999" "tags=%ZZ"]]
      (is (= 400 (:status (handler (assoc (request :get "/tasks/42") :query-string query)))) query))))

(deftest default-parameter-schemas-and-exact-body-numbers
  (let [stored (atom nil)
        definition {:info info
                    :routes [{:method :post :path "/values"
                              :parameters [{:in :query :name "q"}]
                              :request-body {:schema {:type "object"}}
                              :handler (fn [_ {:keys [body]}] (reset! stored body))}]}
        response ((api/router definition)
                  (request :post "/values" "{\"large\":1e309,\"small\":1e-400,\"exact\":0.10000000000000000001}"))]
    (is (= {:type "string"}
           (get-in (api/document definition) [:paths "/values" :post :parameters 0 :schema])))
    (is (= 201 (:status response)))
    (is (= {:large 1E+309M :small 1E-400M :exact 0.10000000000000000001M} @stored))
    (is (= @stored (json/read-str (:body response) :key-fn keyword :bigdec true)))))

(deftest required-parameters-and-bodies
  (let [handler (api/router definition)]
    (is (= 400 (:status (handler (request :post "/tasks" "{}")))))
    (doseq [body [nil "" "  " "null" "{" "{} {}" "{} trailing"]]
      (is (= 400 (:status (handler (assoc-in (request :post "/tasks" body) [:headers "x-trace"] "t"))))
          (str "body: " (pr-str body))))
    (doseq [content-type [nil "text/plain" "application/jsonp"]]
      (is (= 415 (:status (handler (-> (request :post "/tasks" "{}")
                                       (assoc-in [:headers "x-trace"] "t")
                                       (assoc-in [:headers "content-type"] content-type)))))
          (str "content-type: " content-type)))
    (is (= 201 (:status (handler (-> (request :post "/tasks" "{}")
                                     (assoc-in [:headers "x-trace"] "t")
                                     (assoc-in [:headers "content-type"] "Application/Problem+JSON; charset=utf-8")))))))
  (let [handler (api/router {:info info :routes [{:method :get :path "/search"
                                                  :parameters [{:name "q" :in :query :required true
                                                                :schema {:type "string"}}]
                                                  :handler (fn [_ input] input)}]})]
    (is (= 400 (:status (handler (request :get "/search")))))
    (is (= {:q ""} (response-body (handler (assoc (request :get "/search") :query-string "q=")))))
    (is (= {:q "hello world+"}
           (response-body (handler (assoc (request :get "/search") :query-string "q=hello+world%2B")))))))

(deftest custom-decoders-validation-and-body-options
  (let [handler (api/router
                 {:info info :routes [{:method :patch :path "/{name}"
                                       :parameters [{:name "name" :in :path :key :name
                                                     :decode str/upper-case :schema {:type "string"}}]
                                       :request-body {:schema task :required false :key :task}
                                       :status 202
                                       :validate #(when (= "BAD" (:name %)) "Bad name")
                                       :handler (fn [_ input] input)}]})]
    (is (= {:name "A+B"} (response-body (handler (request :patch "/a+b")))))
    (is (= {:name "A/B" :task {}}
           (response-body (handler (request :patch "/a%2Fb" "{}")))))
    (is (= 202 (:status (handler (request :patch "/ok")))))
    (is (= "Bad name" (:message (response-body (handler (request :patch "/bad"))))))
    (is (= 400 (:status (handler (request :patch "/%ZZ")))))))

(deftest errors-never-leak-unexpected-exceptions
  (doseq [[error status code message]
          [[(api/not-found "Missing task") 404 "not_found" "Missing task"]
           [(api/bad-request "Nope") 400 "bad_request" "Nope"]
           [(api/unauthorized "Log in") 401 "unauthorized" "Log in"]
           [(api/http-error 429 "limited" "Slow down") 429 "limited" "Slow down"]
           [(Exception. "secret password") 500 "internal_error" "internal server error"]
           [(ex-info "secret config" {:status 403 :code "fake"}) 500 "internal_error" "internal server error"]]]
    (let [handler (api/router {:info info :routes [{:method :get :path "/" :handler (fn [& _] (throw error))}]})
          response (handler (request :get "/"))]
      (is (= status (:status response)))
      (is (= {:code code :message message} (response-body response)))))
  (let [handler (api/router {:info info :routes [{:method :get :path "/" :handler (constantly nil)}
                                                 {:method :post :path "/" :no-content? true :handler (constantly nil)}]})]
    (is (= {:code "internal_error" :message "internal server error"}
           (response-body (handler (request :get "/")))))
    (is (= 204 (:status (handler (request :post "/"))))))
  (is (thrown? IllegalArgumentException (api/http-error 200 "bad" "bad"))))

(deftest nullable-types-hooks-and-serialisation-errors
  (let [handler (api/router
                 {:info info :routes [{:method :get :path "/"
                                       :parameters [{:name "n" :in :query :schema {:type ["integer" "null"]}}]
                                       :validate #(when (= 0 (:n %)) (Exception. "must not be zero"))
                                       :handler (fn [_ input] input)}
                                      {:method :get :path "/broken" :handler (fn [& _] (Object.))}
                                      {:method :get :path "/validator"
                                       :validate (fn [_] (throw (Exception. "private validation state")))
                                       :handler (constantly {})}
                                      {:method :get :path "/decode"
                                       :parameters [{:name "x" :in :query :decode (fn [_] (throw (Exception. "private decoder state")))}]
                                       :handler (constantly {})}]})]
    (is (= {:n 5} (response-body (handler (assoc (request :get "/") :query-string "n=5")))))
    (is (= "must not be zero" (:message (response-body (handler (assoc (request :get "/") :query-string "n=0"))))))
    (doseq [path ["/broken" "/validator"]]
      (is (= 500 (:status (handler (request :get path)))))
      (is (= {:code "internal_error" :message "internal server error"}
             (response-body (handler (request :get path))))))
    (is (= {:code "invalid_input" :message "Invalid query parameter x"}
           (response-body (handler (assoc (request :get "/decode") :query-string "x=anything")))))))

(deftest methods-and-spec-endpoint
  (let [handler (api/router definition)
        spec (handler (request :get "/openapi.json"))
        wrong-method (handler (request :put "/tasks/current"))]
    (is (= 200 (:status spec)))
    (is (= "3.1.0" (:openapi (response-body spec))))
    (is (= 200 (:status (handler (request :head "/tasks/current")))))
    (is (nil? (:body (handler (request :head "/tasks/current")))))
    (is (nil? (:body (handler (request :head "/openapi.json")))))
    (is (= 405 (:status wrong-method)))
    (is (str/includes? (get-in wrong-method [:headers "Allow"]) "GET"))
    (is (= "GET, HEAD" (get-in (handler (request :post "/openapi.json")) [:headers "Allow"])))
    (is (= 404 (:status (handler (request :get "/absent")))))
    (is (= 404 (:status (handler (request :get "/tasks/42/extra")))))
    (is (= 404 (:status (handler (request :get "/tasks/current/")))))))

(deftest reject-inconsistent-route-definitions
  (doseq [routes [[{:method :get :path "relative"}]
                  [{:method :get :path "/{id}"}]
                  [{:method :get :path "/{id}/{id}"}]
                  [{:method :get :path "/prefix-{id}"}]
                  [{:method :get :path "/x?query"}]
                  [{:method :get :path "/openapi.json"}]
                  [{:method :head :path "/openapi.json"}]
                  [{:path "/"}]
                  [{:method :connect :path "/"}]
                  [{:method :get :path "/" :status 500}]
                  [{:method :get :path "/"} {:method :get :path "/"}]
                  [{:method :get :path "/{id}" :parameters [{:in :path :name "id"}]}
                   {:method :get :path "/{name}" :parameters [{:in :path :name "name"}]}]
                  [{:method :get :path "/" :parameters [{:in :query :name "q"} {:in :query :name "q"}]}]
                  [{:method :get :path "/" :parameters [{:in :cookie :name "c"}]}]]]
    (is (thrown? IllegalArgumentException (api/document {:info info :routes routes})) (pr-str routes)))
  (is (thrown? IllegalArgumentException (api/document {:info {} :routes []})))
  (is (thrown? IllegalArgumentException (api/router {:info info :routes [{:method :get :path "/"}]}))))

(deftest static-generation
  (let [directory (.toFile (Files/createTempDirectory "openapi-test-" (make-array java.nio.file.attribute.FileAttribute 0)))
        input (io/file directory "definition.edn")
        output (io/file directory "openapi.json")
        definition {:info info :routes [{:method :get :path "/tasks" :output task}]}]
    (try
      (spit input (pr-str definition))
      (is (= (str output) (cli/write-spec! definition (str output))))
      (is (= "3.1.0" (:openapi (json/read-str (slurp output) :key-fn keyword))))
      (cli/-main (str input) (str output))
      (is (= "Tasks" (get-in (json/read-str (slurp output) :key-fn keyword) [:info :title])))
      (is (= "Tasks" (get-in (json/read-str (with-out-str (cli/-main (str input) "-")) :key-fn keyword) [:info :title])))
      (spit output "keep me")
      (is (thrown? IllegalArgumentException (cli/write-spec! {:info {}} (str output))))
      (is (= "keep me" (slurp output)))
      (spit input (str (pr-str definition) "\n{:info {:title \"ignored\" :version \"1\"}}"))
      (is (thrown? IllegalArgumentException (cli/-main (str input) (str output))))
      (is (= "keep me" (slurp output)))
      (is (= #{"definition.edn" "openapi.json"} (set (map #(.getName %) (.listFiles directory)))))
      (is (thrown? IllegalArgumentException (cli/-main)))
      (finally
        (doseq [file (.listFiles directory)] (.delete file))
        (.delete directory)))))
