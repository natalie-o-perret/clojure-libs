# API docs

OpenAPI 3.1 generation and a Ring-compatible router from explicit Clojure data.
Schemas are ordinary JSON Schema maps, including refs, nullable types, constraints,
examples, and read/write metadata. No runtime reflection or source analyser.

```clojure
(require '[clojure-libs.api-docs.openapi :as api])

(def definition
  {:info {:title "Tasks" :version "1.0"}
   :components {:securitySchemes {:Bearer api/bearer-auth}}
   :routes
   [{:method :get :path "/tasks/{id}"
     :parameters [{:in :path :name "id" :schema {:type "integer"}}
                  {:in :query :name "notify" :schema {:type "boolean"}}]
     :summary "Find a task" :tags ["tasks"] :operationId "getTask"
     :security [{:Bearer []}]
     :output {:type "object" :properties {:id {:type "integer"}}}
     :handler (fn [request {:keys [id]}] {:id id})}
    {:method :post :path "/tasks"
     :parameters [{:in :header :name "X-Trace" :key :trace :required true
                   :schema {:type "string"}}]
     :request-body {:schema {:type "object"
                             :properties {:title {:type "string" :minLength 1}}}}
     :validate (fn [{:keys [body]}]
                 (when (empty? (:title body)) "title is required"))
     :handler (fn [_ {:keys [body]}] (assoc body :id 42))}]})

(def app (api/router definition))
(app {:request-method :get :uri "/tasks/42" :headers {}})
;; => {:status 200, :headers {...}, :body "{...}"}
(api/document definition) ; OpenAPI map
(api/openapi definition)  ; JSON string
```

Mount `app` using any synchronous Ring adapter. It serves `GET /openapi.json`.
Requests use Ring's `:uri`, `:query-string`, lowercase string header names, and a
JSON string or input stream body. Handlers receive the Ring request and decoded
input. Return JSON-serialisable data, not a Ring response.

## Runtime contract

- Parameters decode to top-level keyword keys, overridden by `:key`. Path
  parameters are always required. Query and header parameters use `:required`.
  Missing optional parameters are omitted. An empty string is a present value.
- Schema types `string`, `integer`, `number`, `boolean`, and query arrays decode
  automatically. Arrays use repeated query keys. A parameter's `:decode` function
  can override scalar decoding. Path `+` stays literal and query `+` becomes space.
  Parameters without a schema or content definition document a string schema.
- POST, PUT, and PATCH decode `:request-body` as JSON under `:body`. Override the
  input key with `:request-body {:key :task ...}`. Body presence is required unless
  `:required false`. GET and DELETE ignore bodies. JSON and `application/*+json`
  content types are accepted. Wrong content types return 415. Malformed input
  returns 400. Multiple JSON values are rejected.
  Body decimal numbers use `BigDecimal`, without floating-point overflow or rounding.
- JSON Schema constraints describe the contract, not runtime validation. Required
  body properties, enum values, formats, and numeric bounds need the `:validate`
  hook. It returns nil on success or a public error message/Throwable on failure.
  Unexpected thrown exceptions produce a generic 500. No validator dependency.
- POST defaults to 201. DELETE and `:no-content? true` return 204. Other routes
  default to 200. `:status` overrides body-bearing success statuses. A nil output
  for a body-bearing response produces a generic 500.
- Throw `(api/not-found "Missing task")`, `(api/bad-request "Invalid task")`,
  `(api/unauthorized "Log in")`, or `(api/http-error 429 "limited" "Slow down")`.
  Other exceptions never expose their messages. Log them in the application.
- GET supports HEAD with no response body. Unknown paths return 404. Known paths
  with unsupported methods return 405 and an Allow header. Literal path segments
  take precedence over variables. Variables must occupy a whole path segment.

Route options include `:summary`, `:description`, `:tags`, `:operationId`,
`:deprecated`, `:security`, and `:responses`. Additional responses are OpenAPI
response maps keyed by status strings. Root options include `:servers`, `:tags`,
`:components`, `:security`, and `:externalDocs`. Security helpers include
`bearer-auth`, `basic-auth`, `api-key-header`, and `api-key-query`. Security metadata
does not authenticate requests. Add normal Ring middleware for authentication,
request size limits, timeouts, logging, and CORS.

## Static spec

```sh
clojure -M -m clojure-libs.api-docs.cli examples/tasks.edn openapi.json
clojure -M -m clojure-libs.api-docs.cli examples/tasks.edn -
```

The CLI reads EDN, not executable source. Runtime handlers are not needed for
generation. `clojure-libs.api-docs.cli/write-spec!` accepts a definition map and
output path. It validates before replacing the output. It uses an atomic move
where the filesystem supports it. The CLI fails rather than emitting a partial
spec. Go's source analyser is not relevant to dynamic Clojure.

## Scalar and Swagger UI

```clojure
(require '[clojure-libs.api-docs.ui.scalar :as scalar]
         '[clojure-libs.api-docs.ui.swagger :as swagger])

(def docs (scalar/handler {:spec-url "/openapi.json" :theme "moon"
                           :config {:layout "classic" :darkMode true}}))
(def swagger-docs
  (swagger/handler {:spec-url "/openapi.json"
                    :config {:filter true :persistAuthorization true}}))
```

Both return Ring handlers for GET/HEAD. Scalar uses a pinned 1.53.0 CDN asset and
Swagger UI uses pinned 5.19.0 assets. No third-party bundles are copied into this
module. Browsers need network access to the CDN by default. Override `:js-url`,
and Swagger's `:preset-url` and `:css-url`, for self-hosting or stricter policies.
Pinned CDN dependencies still carry supply-chain risk.

`:config` passes through JSON options. Scalar also supports `:sources` for
multiple specs, replacing `:spec-url`. Scalar agent and MCP features are disabled
by default. Common page options are `:title`, `:dark-mode?`, `:nonce`, `:env-badge`,
and `:branding` with `:title`, `:subtitle`, `:logo-url`, `:logo-alt`, `:favicon-url`,
and `:favicon-type`. Plain text and JSON are escaped for their HTML/script context.
Asset and branding URLs reject executable schemes. Configuration is trusted
application data. Raw JavaScript interceptors and arbitrary HTML templates are
intentionally not supported. Use your own page if you need executable extensions.

Ported from `go-libs/api-docs` at revision
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`. Go type reflection, Go framework
adapters, and bundled browser assets are replaced by explicit schemas, Ring, and
pinned assets. The router is synchronous and does not include an HTTP server.

Run `clojure -M:test` in this directory.
