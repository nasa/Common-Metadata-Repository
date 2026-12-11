(ns cmr.ingest.migrations.014-add-status-created-at-index-to-granule-bulk-update-tasks
  (:require
   [config.ingest-migrate-helper :as h]))

(defn up
  "Migrates the database up to version 14."
  []
  (println "cmr.ingest.migrations.014-add-status-created-at-index-to-granule-bulk-update-tasks up...")
  (try
    (h/sql "CREATE INDEX CMR_INGEST.gbut_status_created_i ON CMR_INGEST.granule_bulk_update_tasks(STATUS, CREATED_AT)")
    (catch java.sql.SQLException e
      ;; Building it blocks writes, so it may be built by hand first, under this name the queries hint.
      (if (re-find #"ORA-00955" (str (.getMessage e)))
        (println "Index gbut_status_created_i already exists, skipping.")
        (throw e)))))

(defn down
  "Migrates the database down from version 14."
  []
  (println "cmr.ingest.migrations.014-add-status-created-at-index-to-granule-bulk-update-tasks down...")
  (h/sql "DROP INDEX CMR_INGEST.gbut_status_created_i"))
