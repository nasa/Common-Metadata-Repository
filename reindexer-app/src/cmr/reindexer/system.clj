(ns cmr.reindexer.system
  "Defines functions for creating, starting, and stopping the application. Applications are
  represented as a map of components. Design based on
  http://stuartsierra.com/2013/09/15/lifecycle-composition and related posts."
  (:require
   [cmr.acl.core :as acl]
   [cmr.common.api.web-server :as web]
   [cmr.common.cache.in-memory-cache :as mem-cache]
   [cmr.common.log :as log :refer [info]]
   [cmr.common.system :as common-sys]
   [cmr.indexer.data.concepts.granule :as granule]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.system :as idx-system]
   [cmr.metadata-db.config :as mdb-config]
   ;; Loads the Oracle implementations of the concept and provider stores.
   [cmr.metadata-db.services.concept-service]
   [cmr.metadata-db.services.util :as mdb-util]
   [cmr.reindexer.api.routes :as routes]
   [cmr.reindexer.config :as config]
   [cmr.transmit.config :as transmit-config]))

(def ^:private component-order
  "Defines the order to start the components."
  [:log :caches :db :web])

(def ^:private parent-collection-cache-size
  "Number of parent collections kept parsed in memory while their granules are indexed."
  2000)

(defn- create-embedded-indexer
  []
  (-> (idx-system/create-system)
      (dissoc :log :web :queue-broker)
      (assoc-in [:caches granule/parent-collection-cache-key]
                (mem-cache/create-in-memory-cache :lru {} {:threshold parent-collection-cache-size}))
      (assoc-in [:gran-elastic :config :retry-handler] es/elastic-retry-handler)
      (assoc-in [:elastic :config :retry-handler] es/elastic-retry-handler)))

(defn create-system
  "Returns a new instance of the whole application."
  []
  (transmit-config/system-with-connections
   {:instance-name (common-sys/instance-name "reindexer")
    :log (log/create-logger-with-log-level (config/log-level))
    :db (assoc (mdb-util/create-db (mdb-config/db-spec "reindexer-pool"))
               :result-set-fetch-size (mdb-config/result-set-fetch-size))
    :web (web/create-web-server (transmit-config/reindexer-port) routes/make-api)
    :relative-root-url (transmit-config/reindexer-relative-root-url)
    ;; Ids of the providers being reindexed
    :active-providers (atom #{})
    :caches {acl/token-imp-cache-key (acl/create-token-imp-cache)}
    :embedded-systems {:indexer (create-embedded-indexer)}}
   [:access-control :echo-rest]))

(defn start
  "Performs side effects to initialize the system, acquire resources,
  and start it running. Returns an updated instance of the system."
  [system]
  (info "Reindexer system starting")
  (-> system
      (update-in [:embedded-systems :indexer] idx-system/start)
      (common-sys/start component-order)))

(defn stop
  "Performs side effects to shut down the system and release its resources."
  [system]
  (common-sys/stop system component-order)
  (idx-system/stop (get-in system [:embedded-systems :indexer])))
