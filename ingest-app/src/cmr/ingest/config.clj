(ns cmr.ingest.config
  "Contains functions to retrieve ingest specific configuration"
  (:require
   [clojure.string :as string]
   [cmr.common-app.config :as common-config]
   [cmr.common.config :as cfg :refer [defconfig]]
   [cmr.message-queue.config :as queue-config]
   [cmr.oracle.config :as oracle-config]
   [cmr.oracle.connection :as conn]))

(defconfig validate-keywords-default-true-enabled
  "Flag for whether or not cmr-validate-keywords value is defaulted to true or false in backend when missing in ingest api headers"
  {:default true :type Boolean})

(defconfig progressive-update-enabled
  "Flag for whether or not collection progressive update is enabled."
  {:default true :type Boolean})

(defconfig bulk-update-cleanup-minimum-age
  "The minimum age(in days) of the rows in bulk-update-task-status table that can be cleaned up"
  {:default 90
   :type Long})

(defconfig granule-bulk-cleanup-minimum-age
  "The minimum age (in days) of COMPLETE granule bulk update tasks, and their granule statuses,
  that can be cleaned up"
  {:default 90
   :type Long})

(defconfig granule-bulk-cleanup-incomplete-minimum-age
  "The minimum age (in days) of granule bulk update tasks that never reached COMPLETE, and their
  granule statuses, that can be cleaned up. The task status poll stops checking them at this age."
  {:default 90
   :type Long})

(defconfig granule-bulk-cleanup-batch-size
  "The number of bulk_update_gran_status rows the granule bulk update task cleanup deletes per
  committed statement."
  {:default 5000
   :type Long})

(defconfig granule-bulk-cleanup-page-size
  "The number of granule bulk update tasks the cleanup reads and deletes together, at most 1000."
  {:default 1000
   :type Long})

(defconfig granule-bulk-cleanup-batch-pause-ms
  "Milliseconds the granule bulk update task cleanup waits after each full batch, to slow the redo
  it writes if the archiver falls behind."
  {:default 0
   :type Long})

(defconfig granule-bulk-cleanup-max-run-seconds
  "How long one granule bulk update task cleanup run may keep deleting. The next run continues
  where it stopped."
  {:default 1200
   :type Long})

(defconfig granule-bulk-update-tasks-max-rows
  "The maximum number of rows from granule_bulk_update_tasks table
  that can be returned"
  {:default 1000
   :type Long})

(defconfig collection-bulk-update-enabled
  "Flag for whether or not bulk collection update is enabled."
  {:default true :type Boolean})

(defconfig granule-bulk-update-enabled
  "Flag for whether or not bulk granule update is enabled."
  {:default true :type Boolean})

(defconfig granule-umm-version
  "Defines the latest granule umm version accepted by ingest - it's the latest official version.
   This environment variable needs to be manually set when newer UMM version becomes official"
  {:default "1.6.7"})

(defconfig variable-umm-version
  "Defines the latest variable umm version accepted by ingest - it's the latest official version.
   This environment variable needs to be manually set when newer UMM version becomes official"
  {:default "1.9.0"})

(defconfig service-umm-version
  "Defines the latest service umm version accepted by ingest - it's the latest official version.
   This environment variable needs to be manually set when newer UMM version becomes official"
  {:default "1.5.4"})

(defconfig tool-umm-version
  "Defines the latest tool umm version accepted by ingest - it's the latest official version.
   This environment variable needs to be manually set when newer UMM version becomes official"
  {:default "1.2.0"})

(defconfig subscription-umm-version
  "Defines the latest subscription umm version accepted by ingest - it's the latest official version.
   This environment variable needs to be manually set when newer UMM version becomes official"
  {:default "1.1.1"})

(defn ingest-accept-umm-version
  "Returns the latest umm version accepted by ingest for the given concept-type."
  [concept-type]
  (get
   {:collection (common-config/collection-umm-version)
    :granule (granule-umm-version)
    :variable (variable-umm-version)
    :service (service-umm-version)
    :tool (tool-umm-version)
    :subscription (subscription-umm-version)}
   concept-type))

(defconfig ingest-username
  "Ingest database username"
  {:default "CMR_INGEST"})

(defconfig ingest-password
  "Ingest database password"
  {})

(defn db-spec
  "Returns a db spec populated with config information that can be used to connect to oracle"
  [connection-pool-name]
  (conn/db-spec
   connection-pool-name
   (oracle-config/db-url)
   (oracle-config/db-fcf-enabled)
   (oracle-config/db-ons-config)
   (ingest-username)
   (ingest-password)))

(defconfig ingest-queue-name
  "The queue containing provider events like 'index provider collections'."
  {:default "cmr_ingest.queue"})

(defconfig bulk-update-queue-name
  "The queue containing granule bulk update events."
  {:default "cmr_ingest.bulk_update_queue"})

(defconfig ingest-exchange-name
  "The ingest exchange to which ingest event messages are published."
  {:default "cmr_ingest.exchange"})

(defconfig provider-exchange-name
  "The ingest exchange to which provider change and non-ingest messages are published."
  {:default "cmr_ingest_provider.exchange"})

(defconfig bulk-update-exchange-name
  "The ingest exchange to which granule bulk update messages are published."
  {:default "cmr_ingest_bulk_update.exchange"})

(defconfig ingest-queue-listener-count
  "Number of worker threads to use for the queue listener for the provider queue"
  {:default 2
   :type Long})

(defconfig bulk-update-queue-listener-count
  "Number of worker threads to use for the queue listener for the granule bulk update queue"
  {:default 2
   :type Long})

(defn queue-config
  "Returns the queue configuration for the ingest application."
  []
  (assoc (queue-config/default-config)
         :queues [(ingest-queue-name)
                  (bulk-update-queue-name)]
         :exchanges [(ingest-exchange-name)
                     (provider-exchange-name)
                     (bulk-update-exchange-name)]
         :queues-to-exchanges
         {(ingest-queue-name) [(ingest-exchange-name)]
          (bulk-update-queue-name) [(bulk-update-exchange-name)]}))

(defconfig ingest-nrepl-port
  "Port to listen for nREPL connections."
  {:default nil :parser cfg/maybe-long})

(defconfig return-umm-json-validation-errors
  "Flag for whether or not UMM-JSON validation errors should be returned for collections."
  {:default false :type Boolean})

(defconfig return-umm-spec-validation-errors
  "Flag for whether or not UMM Spec validation errors should be returned for collections."
  {:default false :type Boolean})

(defconfig validate-umm-var-keywords
  "Flag for whether or not to validate UMM-Var against KMS keywords."
  {:default false :type Boolean})

(defconfig ingest-subscription-enabled
  "This indicates whether or not ingest granule subscriptions are enabled."
  {:default true :type Boolean})

(defconfig keyword-enforced-providers
  "A list of providers for which keyword validation is enforced on ingest.
   Should be an array of provider ids for which keywords must be present/valid.
   Example  \"PROV1,PROV2\", would enforce keyword validation for PROV1 and PROV2.
   If no providers should have keyword validation enforced, set to an empty array."
  {:default []
   :parser #(->> (string/split % #",")
                 (remove string/blank?)
                 (map string/trim))})
