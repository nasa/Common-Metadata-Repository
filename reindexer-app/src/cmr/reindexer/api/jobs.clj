(ns cmr.reindexer.api.jobs
  "Defines the routes that report on jobs and control them."
  (:require
   [cmr.acl.core :as acl]
   [cmr.reindexer.api.util :refer [bad-request get-param json-response read-body]]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.data.job-store :as job-store]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.jobs :as jobs]
   [cmr.reindexer.services.throttle :as throttle]
   [compojure.core :refer [DELETE GET POST PUT context routes]])
  (:import
   (java.net InetAddress)))

(defn- get-limit
  [params]
  (let [limit (parse-long (or (get-param params :limit) "50"))]
    (if (and limit (<= 1 limit 200))
      limit
      (bad-request "limit must be between 1 and 200"))))

(defn- list-jobs
  [{:keys [job-store]} {:keys [params]}]
  (let [found (job-store/find-jobs job-store (get-param params :status) (get-limit params))]
    (json-response 200 {:jobs (mapv jobs/describe-job found) :count (count found)})))

(defn- status-response
  [status job]
  (json-response status (select-keys job [:job-id :status])))

(defn- resume-job
  [{:keys [job-store] :as system} job-id]
  (let [job (jobs/resume-job job-store job-id)]
    (job-runner/start-job system job)
    (status-response 202 job)))

(defn- get-status
  "Returns the jobs and rate limit of the task that answers, and the health of both clusters."
  [{:keys [running-jobs throttle] :as system}]
  (let [health (es-health/get-health system)]
    (json-response 200 {:task {:id (.getHostName (InetAddress/getLocalHost))
                               :jobs-in-progress (vec (sort (map :job-id (vals @running-jobs))))
                               :rate-limit-per-minute (throttle/get-rate throttle)}
                        :es-health (assoc health :green (es-health/green? health))})))

(defn- set-throttle
  [{:keys [throttle]} request]
  (let [{:keys [rate_per_minute]} (read-body request)]
    (when-not (pos-int? rate_per_minute)
      (bad-request "rate_per_minute must be a positive integer"))
    (throttle/set-rate throttle rate_per_minute (System/currentTimeMillis))
    (json-response 200 {:rate-per-minute rate_per_minute})))

(def job-routes
  (routes
   (GET "/status" {{:keys [system]} :request-context}
     (get-status system))
   (context "/throttle" {{:keys [system] :as request-context} :request-context :as request}
     (GET "/" []
       (json-response 200 {:rate-per-minute (throttle/get-rate (:throttle system))}))
     (PUT "/" []
       (acl/verify-ingest-management-permission request-context :update)
       (set-throttle system request)))
   (context "/jobs" {{{:keys [job-store] :as system} :system :as request-context} :request-context
                     :as request}
     (GET "/" []
       (list-jobs system request))
     (GET "/:job-id" [job-id]
       (json-response 200 (jobs/describe-job (jobs/get-job job-store job-id))))
     (DELETE "/:job-id" [job-id]
       (acl/verify-ingest-management-permission request-context :update)
       (status-response 200 (jobs/cancel-job job-store job-id)))
     (POST "/:job-id/pause" [job-id]
       (acl/verify-ingest-management-permission request-context :update)
       (status-response 200 (jobs/pause-job job-store job-id)))
     (POST "/:job-id/resume" [job-id]
       (acl/verify-ingest-management-permission request-context :update)
       (resume-job system job-id)))))
