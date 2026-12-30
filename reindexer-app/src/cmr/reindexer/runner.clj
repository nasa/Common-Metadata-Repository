(ns cmr.reindexer.runner
  "Entry point for the application. Defines a main method that accepts arguments."
  (:require
   [cmr.common-app.app-events :as events]
   [cmr.common.config :as cfg]
   [cmr.common.log :refer [info]]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.oracle.connection :as oracle]
   [cmr.redis-utils.config :as redis-config]
   [cmr.reindexer.system :as system])
  (:gen-class))

#_{:clj-kondo/ignore [:unresolved-var]}
(defn- set-own-defaults!
  "Replaces the defaults of settings shared with other apps. Environment variables still override them."
  []
  (es/set-max-bulk-operations-per-request! 500)
  (index-service/set-collection-large-file-providers-reindex-batch-size! 20)
  (oracle/set-db-connection-wait-timeout! 30)
  (redis-config/set-redis-pool-max-wait-ms! 3000))

(defn -main
  "Starts the App."
  [& _args]
  ;; Not in create-system, because dev-system runs all apps in one process.
  (set-own-defaults!)
  (let [system (system/start (system/create-system))]
    (info "Running reindexer...")
    (cfg/check-env-vars)
    (events/stop-on-exit-hook (:instance-name system) #(system/stop system))))
