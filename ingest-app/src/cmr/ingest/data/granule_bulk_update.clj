(ns cmr.ingest.data.granule-bulk-update
  "Stores and retrieves granule bulk update status and task information."
  (:require
   [cheshire.core :as json]
   [clj-time.coerce :as time-coerce]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as string]
   [cmr.common.log :refer (debug info error)]
   [cmr.common.services.errors :as errors]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.common.util :refer [defn-timed defn-timed-level] :as util]
   [cmr.ingest.config :as config]
   [cmr.oracle.connection :as oracle]
   [cmr.oracle.sql-utils :as sql-utils]))

(defn- generate-failed-msg
 "Generate the FAILED part of the status message."
 [num-failed-granules]
 (when-not (zero? num-failed-granules)
   (str num-failed-granules " FAILED")))

(defn- generate-skipped-msg
 "Generate the SKIPPED part of the status message."
 [num-failed-granules num-skipped-granules num-total-granules]
 (when-not (zero? num-skipped-granules)
   (if (not (zero? num-failed-granules))
     (if (not= num-total-granules (+ num-failed-granules num-skipped-granules))
       (str ", " num-skipped-granules " SKIPPED")
       (str " and " num-skipped-granules " SKIPPED"))
     (str num-skipped-granules " SKIPPED"))))

(defn- generate-updated-msg
 "Generate the UPDATED part of the status message."
 [num-failed-granules num-skipped-granules num-total-granules]
 (let [num-updated-granules (- num-total-granules
                                  (+ num-failed-granules num-skipped-granules))]
   (when-not (zero? num-updated-granules)
     (if (or (not (zero? num-failed-granules)) (not (zero? num-skipped-granules)))
       (str " and " num-updated-granules " UPDATED")
       (str num-updated-granules " UPDATED")))))

(defn generate-task-status-message
 "Generate overall status message based on number of granule failures and skips."
 [num-failed-granules num-skipped-granules num-total-granules]
 (if (and (zero? num-failed-granules) (zero? num-skipped-granules))
   "All granule updates completed successfully."
   (format "Task completed with %s out of %s total granule update(s)."
           (str (generate-failed-msg num-failed-granules)
                (generate-skipped-msg num-failed-granules num-skipped-granules num-total-granules)
                (generate-updated-msg num-failed-granules num-skipped-granules num-total-granules))
           num-total-granules)))

(defn- instructions->gran-stats
  "Return the bulk_update_gran_status insert values in the form of
   [task_id provider_id granule_ur instruction status] for the given instructions map."
  [task-id provider-id instructions]
  ;; create a granule status row for each granule-ur
  (concat
   (map #(vector task-id provider-id (:granule-ur %) (json/generate-string %) "PENDING")
        instructions)
   ;; set :transaction? false since we are already inside a transaction
   [:transaction? false]))

(defn- normalize-gran-status
  "Returns the normalized granule status"
  [gran-status]
  (-> gran-status
      util/remove-nil-keys
      util/map-keys->kebab-case))

(defn- get-begin-end-dates
  "Returns the begin-date and end-date from the date parameter"
  [date]
  ;;first remove all the spaces, and the commas at the beginning and in the end.
  ;;the valid date should be either like "2000-01-01T10:00:00Z,2000-01-02T10:00:00Z"
  ;;or just one date like "2000-01-01T10:00:00Z".
  (when date
    (let [date-trimmed (string/replace date #"^,|,$| " "")
          dates (string/split date-trimmed #",")
          begin-date (first dates)
          end-date (second dates)]
      (if (and (<= (count dates) 2)
               (or (nil? begin-date) (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z" begin-date))
               (or (nil? end-date) (re-matches #"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z" end-date)))
        [begin-date end-date]
        (throw (Exception. (str "Invalid date: " date)))))))

(defprotocol GranBulkUpdateStore
  "Defines a protocol for getting and storing the granule bulk update status and task-id
  information."
  (get-granule-tasks-by-provider-id [db provider-id params])
  (get-granule-task-by-task-id [db task-id])
  (get-bulk-update-task-granule-status [db task-id])
  (get-bulk-update-granule-status [db task-id concept-id])
  (create-and-save-bulk-granule-update-status [db provider-id user-id request-json-body instructions])
  (update-bulk-granule-update-task-status [db task-id status status-message])
  (update-bulk-update-granule-status [db task-id granule-ur status status-message])
  (reset-bulk-granule-update [db]))

;; Extends the GranBulkUpdateStore to the oracle store so it will work with oracle.
(extend-protocol GranBulkUpdateStore
  cmr.oracle.connection.OracleStore

  (get-granule-tasks-by-provider-id
   [db provider-id params]
   (try
     (jdbc/with-db-transaction
      [conn db]
      ;; Returns a list of bulk update tasks for the provider
      (let [max-rows (config/granule-bulk-update-tasks-max-rows)
            [begin-date end-date] (get-begin-end-dates (:date params))
            stmt (if (and begin-date end-date)
                   (sql-utils/build
                    (sql-utils/select
                     [:created-at :name :task-id :status :status-message :request-json-body]
                     (sql-utils/from "granule_bulk_update_tasks")
                     (sql-utils/where `(and (= :provider-id ~provider-id)
                                            (<= :created-at (:to_utc_timestamp_tz ~end-date))
                                            (>= :created-at (:to_utc_timestamp_tz ~begin-date))))
                     (sql-utils/order-by (sql-utils/desc `(+ :task-id 0)))))
                   (if begin-date
                     (sql-utils/build
                      (sql-utils/select
                       [:created-at :name :task-id :status :status-message :request-json-body]
                       (sql-utils/from "granule_bulk_update_tasks")
                       (sql-utils/where `(and (= :provider-id ~provider-id)
                                              (>= :created-at (:to_utc_timestamp_tz ~begin-date))))
                       (sql-utils/order-by (sql-utils/desc `(+ :task-id 0)))))
                     (sql-utils/build
                      (sql-utils/select
                       [:created-at :name :task-id :status :status-message :request-json-body]
                       (sql-utils/from "granule_bulk_update_tasks")
                       (sql-utils/where `(= :provider-id ~provider-id))
                       (sql-utils/order-by (sql-utils/desc `(+ :task-id 0)))))))
            ;; Note: the column selected out of the database is created_at, instead of created-at.
            statuses (doall (map #(update % :created_at (partial oracle/oracle-timestamp->str-time conn))
                                 (take max-rows (sql-utils/query conn stmt))))
            statuses (map util/map-keys->kebab-case statuses)]
        (map #(update % :request-json-body util/gzip-blob->string)
             statuses)))
     (catch Exception e
        (error "Exception caught in getting granule bulk update tasks: " e)
        (errors/throw-service-error :invalid-data
                                    (str "Error getting granule bulk update tasks: "
                                          (.getMessage e))))))

  (get-granule-task-by-task-id
   [db task-id]
   (jdbc/with-db-transaction
    [conn db]
    (some-> conn
            (sql-utils/find-one
             (sql-utils/select
              [:created-at :name :provider-id :status :status-message :request-json-body]
              (sql-utils/from "granule_bulk_update_tasks")
              (sql-utils/where `(= :task-id ~task-id))))
            util/map-keys->kebab-case
            (update :request-json-body util/gzip-blob->string)
            (update :created-at (partial oracle/oracle-timestamp->str-time conn)))))

  (get-bulk-update-task-granule-status
   [db task-id]
   ;; Get statuses for all granules by task id
   (map normalize-gran-status
        (sql-utils/query db (sql-utils/build
                             (sql-utils/select
                              [:granule-ur :status :status-message]
                              (sql-utils/from "bulk_update_gran_status")
                              (sql-utils/where `(= :task-id ~task-id)))))))

  (get-bulk-update-granule-status
   [db task-id granule-ur]
   ;; Get the status for a particular granule
   (sql-utils/find-one db (sql-utils/select [:status :status-message]
                                            (sql-utils/from "granule_bulk_update_tasks")
                                            (sql-utils/where `(and (= :task-id ~task-id))
                                                             (= :granule-ur ~granule-ur)))))

  (create-and-save-bulk-granule-update-status
   [db provider-id user-id request-json-body instructions]
   ;; In a transaction, add one row to the task status table and for each concept
   (jdbc/with-db-transaction
    [conn db]
    (let [task-id (:nextval (first (sql-utils/query db ["SELECT GRAN_TASK_ID_SEQ.NEXTVAL FROM DUAL"])))
          statement (str "INSERT INTO granule_bulk_update_tasks "
                         "(task_id, provider_id, name, request_json_body, status, user_id, created_at)"
                         "VALUES (?, ?, ?, ?, ?, ?, ?)")
          parsed-json (json/parse-string request-json-body true)
          task-name (get parsed-json :name task-id)
          unique-task-name (format "%s: %s" task-name task-id)
          created-at (time-coerce/to-sql-time (time-keeper/now))
          values [task-id provider-id unique-task-name (util/string->gzip-bytes request-json-body)
                  "IN_PROGRESS" user-id created-at]]
      (jdbc/db-do-prepared db statement values)
      ;; Write a row to granule status for each granule-ur
      (apply jdbc/insert! conn
             "bulk_update_gran_status"
             ["task_id" "provider_id" "granule_ur" "instruction" "status"]
             (instructions->gran-stats task-id provider-id instructions))
      task-id)))

  (update-bulk-granule-update-task-status
   [db task-id status status-message]
   (try
     (let [statement (str "UPDATE granule_bulk_update_tasks "
                          "SET status = ?, status_message = ?, updated_at = ?"
                          "WHERE task_id = ?")
           updated-at (time-coerce/to-sql-time (time-keeper/now))]
       (jdbc/db-do-prepared db statement [status status-message updated-at task-id]))
     (catch Exception e
       (errors/throw-service-error :invalid-data
                                   [(str "Error updating bulk update task status "
                                         (.getMessage e))]))))

  (update-bulk-update-granule-status
    [db task-id granule-ur status status-message]
    (try
      (jdbc/with-db-transaction
        [_conn db]
        (let [statement (str "UPDATE bulk_update_gran_status "
                             "SET status = ?, status_message = ?, updated_at = ?"
                             "WHERE task_id = ? AND granule_ur = ?")
              status-message (util/trunc status-message 4000)
              updated-at (time-coerce/to-sql-time (time-keeper/now))]
          (jdbc/db-do-prepared db statement [status status-message updated-at task-id granule-ur])))
      (catch Exception e
        (error "Exception caught in update bulk update granule status: " e)
        (errors/throw-service-error :invalid-data
                                    [(str "Error updating bulk update granule status "
                                          (.getMessage e))]))))

  (reset-bulk-granule-update
   [db]
   (sql-utils/run-sql db "DELETE FROM bulk_update_gran_status")
   (sql-utils/run-sql db "DELETE FROM granule_bulk_update_tasks")
   (sql-utils/run-sql db "ALTER SEQUENCE gran_task_id_seq restart start with 1")))

(defn context->db
 "Return the path to the database from a given context"
 [context]
 (get-in context [:system :db]))

(defn- now-ms [] (System/currentTimeMillis))

(defn- execute-with-timeout!
  "Runs one statement in its own committed transaction, cancelled after timeout-secs. Returns the
  update count."
  [db sql params timeout-secs]
  (jdbc/with-db-transaction [conn db]
    (with-open [^java.sql.PreparedStatement stmt
                (jdbc/prepare-statement (jdbc/db-connection conn) sql :timeout timeout-secs)]
      (doseq [[i value] (map-indexed vector params)]
        (.setObject stmt (int (inc i)) value))
      ;; executeUpdate, not java.jdbc's executeBatch, which Oracle runs without the timeout.
      (.executeUpdate stmt))))

(defn- in-list
  [values]
  (string/join "," (repeat (count values) "?")))

(defn- old-task-id-page
  "Returns up to page-size ids of tasks with the given status that are older than age-days."
  [db status age-days page-size timeout-secs]
  ;; The index holds SYS_EXTRACT_UTC(created_at), so only a UTC comparison can range-scan it.
  (map :task_id
       (jdbc/query db [{:timeout timeout-secs}
                       (str "SELECT /*+ INDEX(t gbut_status_created_i) */ task_id "
                            "FROM granule_bulk_update_tasks t WHERE status = ? "
                            "AND SYS_EXTRACT_UTC(created_at) < "
                            "SYS_EXTRACT_UTC(SYSTIMESTAMP) - NUMTODSINTERVAL(?, 'DAY') "
                            "AND ROWNUM <= ?")
                       status age-days page-size])))

(defn- delete-granule-status-batch!
  "Deletes and commits up to batch-size granule statuses of the tasks. Returns the number deleted."
  [db task-ids batch-size timeout-secs]
  (execute-with-timeout! db
                         (str "DELETE FROM bulk_update_gran_status WHERE task_id IN ("
                              (in-list task-ids) ") AND ROWNUM <= ?")
                         (conj (vec task-ids) batch-size)
                         timeout-secs))

(defn- delete-tasks!
  "Deletes and commits the tasks. Returns the number deleted."
  [db task-ids timeout-secs]
  (execute-with-timeout! db
                         (str "DELETE FROM granule_bulk_update_tasks WHERE task_id IN ("
                              (in-list task-ids) ")")
                         (vec task-ids)
                         timeout-secs))

(defn- validate-positive!
  [env-var value]
  (when-not (pos? value)
    (throw (IllegalArgumentException. (format "%s must be at least 1, got %s" env-var value)))))

(defn validate-incomplete-cleanup-age!
  "Throws IllegalArgumentException unless the minimum age of unfinished tasks is at least 1."
  []
  (validate-positive! "CMR_GRANULE_BULK_CLEANUP_INCOMPLETE_MINIMUM_AGE"
                      (config/granule-bulk-cleanup-incomplete-minimum-age)))

(defn- validate-cleanup-settings!
  []
  (doseq [[env-var value] {"CMR_GRANULE_BULK_CLEANUP_BATCH_SIZE"
                           (config/granule-bulk-cleanup-batch-size)
                           "CMR_GRANULE_BULK_CLEANUP_PAGE_SIZE"
                           (config/granule-bulk-cleanup-page-size)
                           "CMR_GRANULE_BULK_CLEANUP_MAX_RUN_SECONDS"
                           (config/granule-bulk-cleanup-max-run-seconds)
                           "CMR_GRANULE_BULK_CLEANUP_MINIMUM_AGE"
                           (config/granule-bulk-cleanup-minimum-age)}]
    (validate-positive! env-var value))
  (validate-incomplete-cleanup-age!)
  (when (neg? (config/granule-bulk-cleanup-batch-pause-ms))
    (throw (IllegalArgumentException.
            (str "CMR_GRANULE_BULK_CLEANUP_BATCH_PAUSE_MS must be at least 0, got "
                 (config/granule-bulk-cleanup-batch-pause-ms)))))
  ;; Oracle allows at most 1000 values in an IN list.
  (when (> (config/granule-bulk-cleanup-page-size) 1000)
    (throw (IllegalArgumentException.
            (str "CMR_GRANULE_BULK_CLEANUP_PAGE_SIZE must be at most 1000, got "
                 (config/granule-bulk-cleanup-page-size))))))

(defn cleanup-bulk-granule-tasks
  "Deletes granule bulk update tasks past their retention age a page of tasks at a time: the
  page's granule statuses in committed batches, then its tasks. Tasks that never completed go
  first. Stops at the run time limit or when stop? returns true; the next run continues from
  there."
  ([context]
   (cleanup-bulk-granule-tasks context (constantly false)))
  ([context stop?]
   (validate-cleanup-settings!)
   (let [db (context->db context)
         batch-size (config/granule-bulk-cleanup-batch-size)
         page-size (config/granule-bulk-cleanup-page-size)
         pause-ms (config/granule-bulk-cleanup-batch-pause-ms)
         max-run-seconds (config/granule-bulk-cleanup-max-run-seconds)
         complete-age (config/granule-bulk-cleanup-minimum-age)
         incomplete-age (config/granule-bulk-cleanup-incomplete-minimum-age)
         start (now-ms)
         deadline (+ start (* 1000 max-run-seconds))
         tasks-deleted (volatile! 0)
         statuses-deleted (volatile! 0)
         outcome (volatile! "more remain")
         continue? #(and (< (now-ms) deadline) (not (stop?)))
         ;; So that no statement, e.g. one waiting on a lock, outlasts the run.
         timeout-secs #(max 1 (quot (- deadline (now-ms)) 1000))
         next-page #(seq (or (seq (old-task-id-page db "IN_PROGRESS" incomplete-age page-size
                                                    (timeout-secs)))
                             (old-task-id-page db "COMPLETE" complete-age page-size
                                               (timeout-secs))))
         ;; Returns true once all of the page's statuses are deleted.
         delete-page-statuses! (fn [page]
                                 (loop []
                                   (when (continue?)
                                     (let [deleted (delete-granule-status-batch!
                                                    db page batch-size (timeout-secs))]
                                       (vswap! statuses-deleted + deleted)
                                       (or (< deleted batch-size)
                                           (do
                                             (Thread/sleep (long pause-ms))
                                             (recur)))))))]
     (try
       (loop []
         (when (continue?)
           (if-let [page (next-page)]
             (when (delete-page-statuses! page)
               (vswap! tasks-deleted + (delete-tasks! db page (timeout-secs)))
               (recur))
             (vreset! outcome "nothing left to delete"))))
       ;; The statement timeouts are the run limit, so hitting one is a normal stop.
       (catch java.sql.SQLTimeoutException _
         (vreset! outcome "cancelled a statement at the run time limit; more remain"))
       (catch Exception e
         (vreset! outcome "failed")
         (throw e))
       (finally
         (info (format (str "Granule bulk update task cleanup deleted %d tasks and %d granule "
                            "statuses in %d ms; %s.")
                       @tasks-deleted @statuses-deleted (- (now-ms) start) @outcome)))))))

(defn-timed get-granule-tasks-by-provider
  "Returns granule bulk update tasks by provider"
  [context provider-id params]
  (get-granule-tasks-by-provider-id (context->db context) provider-id params))

(defn get-granule-task-by-id
  "Returns the granule bulk update task by id"
  [context task-id]
  (get-granule-task-by-task-id (context->db context) task-id))

(defn get-bulk-update-granule-statuses-for-task
  [context task-id]
  (get-bulk-update-task-granule-status (context->db context) task-id))

(defn-timed create-granule-bulk-update-task
  "Create all rows for granule bulk update status tables - task status and granule status.
  Returns task id."
  [context provider-id user-id request-json-body instructions]
  (create-and-save-bulk-granule-update-status
   (context->db context) provider-id user-id request-json-body instructions))

(defn-timed update-bulk-update-task-granule-status
  "For the task and concept id, update the granule to the given status with the
   given status message"
  [context task-id granule-ur status status-message]
  (when-not (= "UPDATED" status)
    (info (format "Granule update %s with message: %s" status status-message)))
  (update-bulk-update-granule-status
   (context->db context) task-id granule-ur status status-message))

(defn-timed get-incomplete-granule-task-ids
  "Returns the ids of IN_PROGRESS granule bulk update tasks younger than the cleanup age for
  such tasks, so the status poll normally skips tasks cleanup is deleting."
  [context]
  ;; The index holds SYS_EXTRACT_UTC(created_at), so only a UTC comparison can range-scan it.
  (map :task_id
       (sql-utils/query (context->db context)
                        [(str "SELECT /*+ INDEX(t gbut_status_created_i) */ task_id "
                              "FROM granule_bulk_update_tasks t WHERE status = 'IN_PROGRESS' "
                              "AND SYS_EXTRACT_UTC(created_at) >= "
                              "SYS_EXTRACT_UTC(SYSTIMESTAMP) - NUMTODSINTERVAL(?, 'DAY')")
                         (config/granule-bulk-cleanup-incomplete-minimum-age)])))

(defn validate-task-exists
  "Validates the task exists in the database."
  [context task-id]
  (when-not (sql-utils/find-one
             (context->db context)
             (sql-utils/select
              [:task-id]
              (sql-utils/from "granule_bulk_update_tasks")
              (sql-utils/where `(= :task-id ~task-id))))
    (errors/throw-service-errors
     :not-found
     [(format "No granule bulk granule update task with ID [%s] found."
              (util/html-escape task-id))]))
  task-id)

(defn-timed task-completed?
  "Returns false if there are any granule updates marked PENDING."
  [context task-id]
  (validate-task-exists context task-id)
  (let [db (context->db context)]
    (nil? (sql-utils/find-one
           db
           (sql-utils/select
            [:granule-ur :status]
            (sql-utils/from "bulk_update_gran_status")
            (sql-utils/where `(and (= :status "PENDING")
                                   (= :task-id ~task-id))))))))

(defn-timed-level mark-task-complete debug
  "Marks a granule bulk task as COMPLETE and sets the status message.
  It will throw an exception if there still granules marked as PENDING."
  [context task-id]
  (let [db (context->db context)
        task-granules (sql-utils/query
                       db
                       (sql-utils/build
                        (sql-utils/select
                         [:granule-ur :status]
                         (sql-utils/from "bulk_update_gran_status")
                         (sql-utils/where `(= :task-id ~task-id)))))
        pending-granules (filter #(= "PENDING" (:status %)) task-granules)
        failed-granules (filter #(= "FAILED" (:status %)) task-granules)
        skipped-granules (filter #(= "SKIPPED" (:status %)) task-granules)]
    (if (zero? (count pending-granules))
      (update-bulk-granule-update-task-status db task-id "COMPLETE"
                                              (generate-task-status-message
                                               (count failed-granules)
                                               (count skipped-granules)
                                               (count task-granules)))
      (throw (ex-info
              (str "Tried to mark bulk-granule-update-task as complete "
                   "when there are still granules marked as PENDING.")
              {:task-id task-id
               :pending-granule pending-granules})))))

(defn reset-db
  "Clear bulk update db"
  [context]
  (reset-bulk-granule-update (context->db context)))
