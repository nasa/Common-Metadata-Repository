(ns cmr.reindexer.api.routes
  "Defines the HTTP URL routes for the application."
  (:require
   [cheshire.core :as json]
   [clj-time.core :as t]
   [clj-time.format :as f]
   [clojure.string :as string]
   [cmr.acl.core :as acl]
   [cmr.common-app.api.request-logger :as req-log]
   [cmr.common-app.api.routes :as common-routes]
   [cmr.common-app.config :as common-config]
   [cmr.common.api.context :as context]
   [cmr.common.api.errors :as api-errors]
   [cmr.common.date-time-parser :as date-time-parser]
   [cmr.common.log :refer [error]]
   [cmr.common.services.errors :as errors]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.services.provider-scan :as provider-scan]
   [compojure.core :refer [GET POST context routes]]
   [compojure.route :as route]
   [ring.middleware.keyword-params :as keyword-params]
   [ring.middleware.params :as params])
  (:import
   (java.util UUID)))

(defn- json-response
  [status body]
  {:status status
   :headers {common-routes/CONTENT_TYPE_HEADER "application/json; charset=utf-8"}
   :body (json/generate-string body)})

(def ^:private max-days-in-past
  "How far back a run's after date can be without the override header."
  30)

(defn- get-param
  "Returns the value of a query parameter, or nil when it is absent or blank."
  [params param-key]
  (let [value (get params param-key)]
    (when (sequential? value)
      (errors/throw-service-error
       :bad-request (format "%s must be given only once" (name param-key))))
    (when-not (string/blank? value)
      value)))

(defn- parse-date
  "Dates are written into the scan SQL, so only the exact format is accepted."
  [param-name value]
  (when value
    (or (when (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z" value)
          (date-time-parser/try-parse-datetime value))
        (errors/throw-service-error
         :bad-request
         (format "%s must be ISO8601 UTC with Z suffix (e.g. 2024-01-01T00:00:00Z)" param-name)))))

(defn- get-date-range
  "Returns the validated :after and :before dates of the run."
  [params override-date-limit?]
  (let [now (time-keeper/now)
        after (get-param params :after)
        ;; Granules ingested during the run are left to normal indexing.
        before (or (get-param params :before)
                   (f/unparse (f/formatters :date-time-no-ms) now))
        after-date (parse-date "after" after)
        before-date (parse-date "before" before)]
    (when (and after-date (not (t/before? after-date before-date)))
      (errors/throw-service-error
       :bad-request "after must be before the before parameter, which defaults to now"))
    (when (and after-date
               (not override-date-limit?)
               (t/before? after-date (t/minus now (t/days max-days-in-past))))
      (errors/throw-service-error
       :bad-request
       (format "after is more than %d days in the past; set X-CMR-Override-Date-Limit: true to bypass"
               max-days-in-past)))
    {:after after :before before}))

(defn- get-max-windows
  [params]
  (when-let [value (get-param params :max_windows)]
    (if (re-matches #"[1-9]\d{0,8}" value)
      (parse-long value)
      (errors/throw-service-error :bad-request "max_windows must be a positive integer"))))

(defn- get-granule-provider
  "Returns the provider, or throws a 400 when its granules can't be reindexed."
  [db provider-id]
  (let [provider (providers/get-provider db provider-id)]
    (cond
      (nil? provider)
      (errors/throw-service-error :bad-request (format "Unknown provider ID: %s" provider-id))

      (:small provider)
      (errors/throw-service-error
       :bad-request (format "Granule reindexing is disabled for small provider %s" provider-id))

      :else provider)))

(defn- claim-provider
  "Marks the provider as being reindexed, or throws a 409 when it already is."
  [active-providers provider-id]
  (let [[already-active _] (swap-vals! active-providers conj provider-id)]
    (when (contains? already-active provider-id)
      (errors/throw-service-error
       :conflict (format "Provider %s is already being reindexed" provider-id)))))

(defn- reindex-provider-granules
  "Starts reindexing the provider's granules in the background."
  [{{:keys [db active-providers] :as system} :system} provider-id {:keys [headers params]}]
  (let [override-date-limit? (= "true" (some-> (get headers "x-cmr-override-date-limit")
                                               string/lower-case))
        scan-params (assoc (get-date-range params override-date-limit?)
                           :max-windows (get-max-windows params))
        provider (get-granule-provider db provider-id)
        request-id (str (UUID/randomUUID))]
    (claim-provider active-providers provider-id)
    (future
      (try
        (provider-scan/reindex-provider system request-id provider scan-params)
        (catch Throwable e
          (error e (format "Reindex %s of provider %s failed" request-id provider-id)))
        (finally
          (swap! active-providers disj provider-id))))
    (json-response 202 {:request_id request-id
                        :message (format "Reindex started for provider %s" provider-id)})))

(defn- build-routes [system]
  (routes
   (context (:relative-root-url system) []
     ;; Reports only that the app is up. The load balancer replaces a task that fails this check, and
     ;; an Elasticsearch or database outage must not end a running job.
     (GET "/health" []
       (json-response 200 {:service "cmr-reindexer"
                           :version (common-config/release-version)
                           :status "ok"}))
     (POST "/reindex/granules/provider/:provider-id" [provider-id :as {:keys [request-context] :as request}]
       (acl/verify-ingest-management-permission request-context :update)
       (reindex-provider-granules request-context provider-id request)))
   (route/not-found "Not Found")))

(defn make-api [system]
  (-> (build-routes system)
      acl/add-authentication-handler
      api-errors/invalid-url-encoding-handler
      api-errors/exception-handler
      common-routes/add-request-id-response-handler
      req-log/log-ring-request ;; Must be after request id
      (context/build-request-context-handler system)
      keyword-params/wrap-keyword-params
      common-routes/pretty-print-response-handler
      params/wrap-params
      req-log/add-time-stamp))
