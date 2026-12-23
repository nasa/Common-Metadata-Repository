(ns cmr.reindexer.api.reindex
  "Defines the routes that start reindexing jobs."
  (:require
   [clj-time.core :as t]
   [clojure.string :as string]
   [cmr.acl.core :as acl]
   [cmr.common.concepts :as common-concepts]
   [cmr.common.date-time-parser :as date-time-parser]
   [cmr.common.services.errors :as errors]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.api.util :refer [bad-request get-param json-response read-body]]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.jobs :as jobs]
   [compojure.core :refer [POST context routes]]))

(def ^:private max-days-in-past
  "How far back a run's after date can be without the override header."
  30)

(defn- parse-date
  "Dates are written into the scan SQL, so only the exact format is accepted."
  [param-name value]
  (when value
    (or (when (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z" value)
          (date-time-parser/try-parse-datetime value))
        (bad-request
         (format "%s must be ISO8601 UTC with Z suffix (e.g. 2024-01-01T00:00:00Z)" param-name)))))

(defn- get-date-range
  "Returns the validated :after and :before dates of the run."
  [{:keys [params headers]}]
  (let [now (time-keeper/now)
        override-date-limit? (= "true" (some-> (get headers "x-cmr-override-date-limit")
                                               string/lower-case))
        after (get-param params :after)
        ;; Granules ingested during the run are left to normal indexing.
        before (or (get-param params :before) (jobs/format-time now))
        after-date (parse-date "after" after)
        before-date (parse-date "before" before)]
    (when (and after-date (not (t/before? after-date before-date)))
      (bad-request "after must be before the before parameter, which defaults to now"))
    (when (and after-date
               (not override-date-limit?)
               (t/before? after-date (t/minus now (t/days max-days-in-past))))
      (bad-request
       (format "after is more than %d days in the past; set X-CMR-Override-Date-Limit: true to bypass"
               max-days-in-past)))
    {:after after :before before}))

(defn- check-granule-providers
  "Throws a 400 when the granules of any of the providers can't be reindexed. They can't for small
  providers, which share a table that isn't paged efficiently by provider."
  [db provider-ids]
  (let [id->provider (into {} (map (juxt :provider-id identity)) (providers/get-providers db))]
    (when-let [unknown (seq (remove id->provider provider-ids))]
      (bad-request (str "Unknown provider ID: " (string/join ", " unknown))))
    (when-let [small (seq (filter (comp :small id->provider) provider-ids))]
      (bad-request (str "Granule reindexing is disabled for small provider "
                        (string/join ", " small))))))

(defn- source-url
  "Returns the URL for the job record, which anyone can read, so without the token it may have.
  util/scrub-url-tokens keeps part of a token."
  [{:keys [uri query-string]}]
  (cond-> uri
    query-string (str "?" (string/replace query-string #"(?i)(^|&)token=[^&]*" "$1token=XXX"))))

(defn- start-job
  "Creates a job and starts it in the background."
  [{:keys [job-store] :as system} request fields message]
  (let [job (jobs/create-job job-store (assoc fields :source-url (source-url request)))]
    (job-runner/start-job system job)
    (json-response 202 {:request-id (:job-id job) :message message})))

(defn- reindex-all-granules
  [{:keys [db] :as system} request]
  (start-job system request
             (merge (get-date-range request)
                    {:concept-type "granules"
                     :providers-requested (->> (providers/get-providers db)
                                               (remove :small)
                                               (map :provider-id)
                                               sort)})
             "Reindex started for all providers"))

(defn- reindex-provider-granules
  [{:keys [db] :as system} request provider-id]
  (let [date-range (get-date-range request)]
    (check-granule-providers db [provider-id])
    (start-job system request
               (merge date-range {:concept-type "granules-by-provider"
                                  :providers-requested [provider-id]})
               (format "Reindex started for provider %s" provider-id))))

(defn- reindex-providers-granules
  [{:keys [db] :as system} request]
  (let [date-range (get-date-range request)
        {:keys [provider_ids]} (read-body request)
        provider-ids (when (sequential? provider_ids) (distinct provider_ids))]
    (when-not (and (seq provider-ids) (every? string? provider-ids))
      (bad-request "provider_ids must be a list of provider IDs"))
    (check-granule-providers db provider-ids)
    (start-job system request
               (merge date-range {:concept-type "granules-by-providers"
                                  :providers-requested provider-ids})
               (format "Reindex started for %d providers" (count provider-ids)))))

(defn- reindex-collection-granules
  [{:keys [db] :as system} request collection-id]
  ;; The id is written into the scan SQL.
  (when-not (re-matches #"C\d{1,18}-[A-Z0-9_]+" collection-id)
    (bad-request (format "Invalid collection ID format: %s" collection-id)))
  (let [date-range (get-date-range request)]
    (check-granule-providers db [(common-concepts/concept-id->provider-id collection-id)])
    (start-job system request
               (merge date-range {:concept-type "granules-by-collection"
                                  :collection-id collection-id})
               (format "Reindex started for collection %s" collection-id))))

(defn- reindex-concept-type
  [{:keys [db] :as system} request concept-type]
  (when-not (job-runner/concept-type-route->concept-type concept-type)
    (errors/throw-service-error :not-found (format "Unknown concept type: %s" concept-type)))
  (start-job system request
             {:concept-type concept-type
              :before (jobs/format-time (time-keeper/now))
              ;; Collections have a table for each provider.
              :providers-requested (when (= "collections" concept-type)
                                     (sort (map :provider-id (providers/get-providers db))))}
             (format "Reindex started for concept type %s" concept-type)))

(def ^:private single-concept-types
  "The types that can be reindexed one concept at a time."
  (into #{:collection :granule :variable :service :tool :subscription}
        (common-concepts/get-generic-concept-types-array)))

(defn- find-live-revision-id
  "Returns the latest revision id of the concept, or nil when it doesn't exist, is deleted or isn't of a
  type that can be reindexed."
  [db concept-id]
  (let [{:keys [concept-type provider-id]} (common-concepts/parse-concept-id concept-id)]
    (when-let [provider (cond
                          (#{:collection :granule} concept-type) (providers/get-provider db provider-id)
                          ;; Not looked up: the CMR provider, which some of these have, isn't a real one.
                          (single-concept-types concept-type) {:provider-id provider-id})]
      (let [{:keys [revision-id deleted]} (first (concepts/get-latest-concepts
                                                  db concept-type provider [concept-id]))]
        (when-not deleted
          revision-id)))))

(defn- reindex-concept
  "Indexes one concept during the request, the way the indexer does after an ingest."
  [{:keys [db job-store] :as system} request concept-id]
  ;; A longer number can't be parsed. Finding the concept checks the rest of the id.
  (when-not (re-matches #"\D+\d{1,18}-.+" concept-id)
    (bad-request (format "Invalid concept ID format: %s" concept-id)))
  (let [revision-id (or (find-live-revision-id db concept-id)
                        (errors/throw-service-error
                         :not-found (format "Concept not found: %s" concept-id)))]
    (when-not (es-health/ready? (es-health/get-health system))
      (errors/throw-service-error :service-unavailable
                                  "Elasticsearch is not green; retry later"))
    (let [{:keys [embedded-systems]} (concept-indexer/with-fresh-caches
                                      system (common-concepts/concept-id->type concept-id))
          _ (index-service/index-concept-by-concept-id-revision-id
             {:system (:indexer embedded-systems)} concept-id revision-id {:ignore-conflict? true})
          job (jobs/save-completed-job job-store {:concept-type "concept"
                                                  :concept-id concept-id
                                                  :source-url (source-url request)
                                                  :total-dispatched 1})]
      (json-response 202 {:request-id (:job-id job)
                          :message (format "Reindexed concept %s" concept-id)}))))

(def reindex-routes
  (context "/reindex" {{:keys [system] :as request-context} :request-context :as request}
    (do
      (acl/verify-ingest-management-permission request-context :update)
      (routes
       (POST "/granules" []
         (reindex-all-granules system request))
       (POST "/granules/providers" []
         (reindex-providers-granules system request))
       (POST "/granules/provider/:provider-id" [provider-id]
         (reindex-provider-granules system request provider-id))
       (POST "/granules/collection/:collection-id" [collection-id]
         (reindex-collection-granules system request collection-id))
       (POST "/concept/:concept-id" [concept-id]
         (reindex-concept system request concept-id))
       (POST "/:concept-type" [concept-type]
         (reindex-concept-type system request concept-type))))))
