(ns cmr.reindexer.api.routes
  "Defines the HTTP URL routes for the application."
  (:require
   [cmr.acl.core :as acl]
   [cmr.common-app.api.request-logger :as req-log]
   [cmr.common-app.api.routes :as common-routes]
   [cmr.common-app.config :as common-config]
   [cmr.common.api.context :as context]
   [cmr.common.api.errors :as api-errors]
   [cmr.reindexer.api.jobs :refer [job-routes]]
   [cmr.reindexer.api.reindex :refer [reindex-routes]]
   [cmr.reindexer.api.util :refer [json-response]]
   [compojure.core :refer [GET context routes]]
   [compojure.route :as route]
   [ring.middleware.keyword-params :as keyword-params]
   [ring.middleware.params :as params]))

(defn- build-routes [system]
  (routes
   (context (:relative-root-url system) []
     ;; Reports only that the app is up. The load balancer replaces a task that fails this check, and
     ;; an Elasticsearch or database outage must not end a running job.
     (GET "/health" []
       (json-response 200 {:service "cmr-reindexer"
                           :version (common-config/release-version)
                           :status "ok"}))
     job-routes
     reindex-routes)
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
