(ns cmr.reindexer.system
  "Defines functions for creating, starting, and stopping the application. Applications are
  represented as a map of components. Design based on
  http://stuartsierra.com/2013/09/15/lifecycle-composition and related posts."
  (:require
   [cmr.acl.core :as acl]
   [cmr.common.api.web-server :as web]
   [cmr.common.log :as log :refer [info]]
   [cmr.common.system :as common-sys]
   [cmr.indexer.system :as idx-system]
   [cmr.metadata-db.config :as mdb-config]
   ;; Loads the Oracle implementations of the concept and provider stores.
   [cmr.metadata-db.services.concept-service]
   [cmr.metadata-db.services.util :as mdb-util]
   [cmr.reindexer.api.routes :as routes]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.dynamo-job-store :as dynamo-job-store]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.throttle :as throttle]
   [cmr.transmit.config :as transmit-config]))

(def ^:private component-order
  "Defines the order to start the components."
  [:log :caches :db :web])

(defn create-system
  "Returns a new instance of the whole application."
  []
  (transmit-config/system-with-connections
   (merge
    {:instance-name (common-sys/instance-name "reindexer")
     :log (log/create-logger-with-log-level (config/log-level))
     :db (assoc (mdb-util/create-db (mdb-config/db-spec "reindexer-pool"))
                :result-set-fetch-size (mdb-config/result-set-fetch-size))
     :web (web/create-web-server (transmit-config/reindexer-port) routes/make-api)
     :relative-root-url (transmit-config/reindexer-relative-root-url)
     :job-store (dynamo-job-store/create-job-store)
     :throttle (throttle/create-throttle (config/reindexer-rate-per-minute))
     ;; The last health read from Elasticsearch
     :es-health (atom nil)
     :caches {acl/token-imp-cache-key (acl/create-token-imp-cache)}
     :embedded-systems {:indexer (dissoc (idx-system/create-system) :log :web :queue-broker)}}
    (job-runner/create-runner))
   [:access-control :echo-rest]))

(defn start
  "Performs side effects to initialize the system, acquire resources,
  and start it running. Returns an updated instance of the system."
  [system]
  (info "Reindexer system starting")
  (let [started-system (-> system
                           (update-in [:embedded-systems :indexer] idx-system/start)
                           (common-sys/start component-order))]
    (job-runner/start-lease-keeper started-system)
    started-system))

(defn stop
  "Performs side effects to shut down the system and release its resources."
  [system]
  ;; First, because running jobs use everything else.
  (job-runner/stop system)
  (common-sys/stop system component-order)
  (idx-system/stop (get-in system [:embedded-systems :indexer])))
