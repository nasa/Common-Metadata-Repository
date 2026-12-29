(ns cmr.reindexer.services.job-runner
  "Runs jobs on background threads and renews their leases. A job saves its cursor after every window or
  page, and continues from it after a pause, a failure or the loss of its task."
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [cmr.common.concepts :as common-concepts]
   [cmr.common.log :refer [error info warn]]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.common.util :as util]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.concept-scan :as concept-scan]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.reindexer.services.jobs :as jobs]
   [cmr.reindexer.services.throttle :as throttle])
  (:import
   (java.util.concurrent Semaphore TimeUnit)))

(def ^:private max-granule-scans
  "Maximum number of granule scans a task runs at once, so that they can't take every database
  connection."
  5)

(def ^:private check-in-ms
  "How often a worker checks if its job was paused, cancelled or taken over."
  2000)

(def ^:private retry-waits
  "Milliseconds a job waits after each failure in a row. The last one repeats."
  [10000 20000 30000])

(def ^:private max-failures
  "Failures in a row, about an hour of retries, after which a job is marked as failed."
  120)

(def ^:private stop-timeout-ms
  "How long a stopping task waits for its workers. ECS kills the task after 30 seconds."
  20000)

(def concept-type-route->concept-type
  "Maps the plural concept types in URLs and job records to concept types."
  (into {}
        (map (juxt common-concepts/pluralize-concept-type-name identity))
        (concat [:collection :variable :service :tool :subscription :generic]
                common-concepts/get-generic-non-draft-concept-types-array)))

(defn create-runner
  "Returns the state of the task's workers, for the system map."
  []
  {;; Delivered when the task has to stop
   :stop-signal (promise)
   ;; Map of owner to job for every job this task is running
   :running-jobs (atom {})
   :granule-scan-slots (Semaphore. max-granule-scans true)})

(defn- log-event
  [event]
  (info (json/generate-string event)))

(defn- now-ms
  []
  (System/currentTimeMillis))

;; A worker is the system plus the :job it runs, :checked-in-at (an atom), :failures (an atom with the
;; number of failures since it last saved its cursor) and :totals (an atom with the job's counts).

(defn- stop-worker
  "Ends the worker without marking the job."
  [reason]
  (throw (ex-info reason {:type ::stopped})))

(defn- stopped?
  [e]
  (= ::stopped (:type (ex-data e))))

(defn- update-job
  "Changes the worker's job and renews its lease. Stops the worker if the job is no longer its own."
  [{:keys [job-store job checked-in-at]} changes]
  (when-not (jobs/update-running-job job-store job changes)
    (stop-worker "The job was paused, cancelled or taken over"))
  (reset! checked-in-at (now-ms)))

(defn- check-in
  "Stops the worker if the task is stopping or the job is no longer its own. Checks the job store at
  most every check-in-ms."
  [{:keys [stop-signal checked-in-at] :as worker}]
  (when (realized? stop-signal)
    (stop-worker "The task is stopping"))
  (when (>= (- (now-ms) @checked-in-at) check-in-ms)
    (update-job worker {})))

(defn- wait
  [{:keys [stop-signal] :as worker} ms]
  (deref stop-signal (min ms check-in-ms) nil)
  (check-in worker))

(defn- wait-for-green-elastic
  "Checks in, and returns once both Elasticsearch clusters are ready, which normally means green."
  [{:keys [job] :as worker}]
  (check-in worker)
  (loop [waiting? false]
    (let [health (es-health/get-health worker)]
      (if (es-health/ready? health)
        (when waiting?
          (log-event {:event "resumed-es-green" :request-id (:job-id job)}))
        (do
          (when-not waiting?
            (log-event {:event "waiting-es-not-green" :request-id (:job-id job) :health health}))
          (wait worker check-in-ms)
          (recur true))))))

(defn- wait-for-throttle
  [{:keys [throttle] :as worker} concept-count]
  (let [wait-ms (throttle/request throttle concept-count (now-ms))]
    (when (pos? wait-ms)
      (wait worker wait-ms)
      (recur worker concept-count))))

(defn- job->concept-type
  [{:keys [concept-type] :as job}]
  (if (jobs/granule-scan? job)
    :granule
    (concept-type-route->concept-type concept-type)))

(defn- group-concepts
  "Returns [concept-type provider concept-ids] for each type and provider among the concepts."
  [{:keys [job]} provider concept-ids]
  (if provider
    [[(job->concept-type job) provider concept-ids]]
    ;; The other types have one table for all providers.
    (let [{known true unknown false} (group-by (comp some? common-concepts/concept-id->type) concept-ids)]
      (when unknown
        ;; Documents of a generic type stay in the table when the type is no longer approved.
        (warn (format "Skipping concepts of unknown types: %s" (string/join ", " unknown))))
      (for [[[concept-type provider-id] concept-ids]
            (group-by (juxt common-concepts/concept-id->type common-concepts/concept-id->provider-id)
                      known)]
        [concept-type {:provider-id provider-id} concept-ids]))))

(defn- batch-size
  [concept-type {:keys [provider-id]}]
  (if (= :collection concept-type)
    ;; Some providers have collections so large that a full batch doesn't fit in memory.
    (min (config/reindexer-index-batch-size) (index-service/determine-reindex-batch-size provider-id))
    (config/reindexer-index-batch-size)))

(defn- index-page
  "Indexes the concepts in batches. Returns the summed results."
  [{:keys [job] :as worker} provider concept-ids]
  ;; Fresh for each page, because a run can last days.
  (let [worker (concept-indexer/with-fresh-caches worker (job->concept-type job))]
    (reduce (fn [totals [concept-type provider batch]]
              (wait-for-green-elastic worker)
              (wait-for-throttle worker (count batch))
              (merge-with + totals (concept-indexer/index-concepts worker concept-type provider batch)))
            {}
            (for [[concept-type provider concept-ids] (group-concepts worker provider (distinct concept-ids))
                  batch (partition-all (batch-size concept-type provider) concept-ids)]
              [concept-type provider batch]))))

(defn- find-granule-window
  "Returns the next window of a provider's granule table, or nil when there are no more granules."
  [db provider cursor date-range]
  (let [find-window (fn [start-id]
                      (let [end-id (+ start-id (config/reindexer-id-range-chunk-size))]
                        {:last-id end-id
                         :concept-ids (concept-scan/find-granules-in-window
                                       db provider start-id end-id date-range)}))
        {:keys [concept-ids last-id] :as window} (some-> cursor find-window)]
    (if (seq concept-ids)
      window
      ;; Only at the start and after an empty window: a dated probe is costly.
      (some-> (concept-scan/find-next-id db provider (or last-id 0) date-range) find-window))))

(defn- find-next-page
  "Returns the job's next window or page after the cursor, or nil when there are no more."
  [{:keys [db job]} provider cursor]
  (let [{:keys [collection-id before]} job
        date-range (select-keys job [:after :before])]
    (cond
      (jobs/provider-scan? job)
      (find-granule-window db provider cursor date-range)

      collection-id
      (concept-scan/find-collection-granules db provider collection-id cursor
                                             (config/reindexer-page-size) date-range)

      :else
      (concept-scan/find-concepts db provider (job->concept-type job) cursor
                                  (config/reindexer-page-size) before))))

(defn- scan
  "Indexes everything after the cursor, of one provider unless provider is nil."
  [{:keys [job failures totals] :as worker} {:keys [provider-id] :as provider} cursor]
  (loop [cursor cursor]
    (wait-for-green-elastic worker)
    (let [[scan-ms page] (util/time-execution (find-next-page worker provider cursor))]
      (when-let [{:keys [concept-ids last-id]} page]
        (let [[index-ms results] (util/time-execution (index-page worker provider concept-ids))
              {:keys [loaded failed conflicts] :or {loaded 0 failed 0 conflicts 0}} results]
          (swap! totals #(merge-with + % {:total-dispatched loaded
                                          :total-failed failed
                                          :total-conflicts conflicts
                                          :active-ms (+ scan-ms index-ms)}))
          ;; Saved with the cursor so that repeated work isn't counted twice, and set rather than added
          ;; to because the AWS client can send an update twice.
          (update-job worker {:set (merge @totals
                                          {:progressed-at (jobs/format-time (time-keeper/now))}
                                          (util/remove-nil-keys {:scan-cursor last-id
                                                                 :scan-provider provider-id}))})
          (reset! failures 0)
          (log-event (merge results {:event "page-indexed" :request-id (:job-id job)
                                     :provider-id provider-id :cursor last-id
                                     :ids-found (count concept-ids)
                                     :scan-ms scan-ms :index-ms index-ms}))
          (recur last-id))))))

(defn- run-scans
  "Scans what the job hasn't finished yet."
  [{:keys [db job] :as worker}]
  (let [{:keys [providers-requested collection-id scan-cursor scan-provider]} job]
    (cond
      providers-requested
      (doseq [provider-id (jobs/remaining-providers job)]
        ;; A provider deleted since the job started has nothing left to index.
        (when-let [provider (providers/get-provider db provider-id)]
          (scan worker provider (when (= provider-id scan-provider) scan-cursor)))
        ;; In one update, so the cursor can't be applied to the next provider.
        (update-job worker {:add {:providers-done #{provider-id}}
                            :remove [:scan-cursor :scan-provider]}))

      collection-id
      (when-let [provider (providers/get-provider
                           db (common-concepts/concept-id->provider-id collection-id))]
        (scan worker provider scan-cursor))

      :else
      (scan worker nil scan-cursor))))

(defn- record-error
  [{:keys [job-store job]} e]
  (try
    (jobs/update-running-job job-store job {:set {:last-error (str e)}})
    (catch Exception e
      (warn e (format "Couldn't save the error of job %s" (:job-id job))))))

(defn- with-scan-slot
  "Calls f once one of the task's granule scan slots is free."
  [{:keys [^Semaphore granule-scan-slots] :as worker} f]
  (while (not (.tryAcquire granule-scan-slots check-in-ms TimeUnit/MILLISECONDS))
    (check-in worker))
  (try
    (f)
    (finally
      (.release granule-scan-slots))))

(defn- finish
  [{:keys [job-store job]} status]
  (when (jobs/finish-job job-store job status)
    (log-event {:event "job-finished" :request-id (:job-id job) :status status})))

(defn- run-to-end
  "Runs the job from its last saved cursor and marks it as completed."
  [{:keys [job-store job] :as worker}]
  (check-in worker)
  (let [saved-job (jobs/get-job job-store (:job-id job))
        worker (assoc worker
                      ;; The saved owner can already be another worker.
                      :job (assoc saved-job :owner (:owner job))
                      :totals (atom (select-keys saved-job [:total-dispatched :total-failed
                                                            :total-conflicts :active-ms])))]
    (if (jobs/granule-scan? job)
      (with-scan-slot worker #(run-scans worker))
      (run-scans worker))
    (finish worker "completed")))

(defn- run-with-retries
  "Runs the job, continuing from its cursor after a failure. Throws after too many failures without
  progress."
  [{:keys [job stop-signal failures] :as worker}]
  (when-let [e (try
                 (run-to-end worker)
                 nil
                 (catch Exception e
                   e))]
    (when (stopped? e)
      (throw e))
    (record-error worker e)
    (when (>= (swap! failures inc) max-failures)
      (throw e))
    (warn e (format "Job %s failed, retrying from its cursor" (:job-id job)))
    (deref stop-signal (get retry-waits (dec @failures) (peek retry-waits)) nil)
    (recur worker)))

(defn- run
  [{:keys [job-store job stop-signal] :as worker}]
  (try
    (run-with-retries worker)
    (catch Throwable e
      (if (stopped? e)
        (do
          (log-event {:event "job-stopped" :request-id (:job-id job) :reason (ex-message e)})
          (when (realized? stop-signal)
            (jobs/hand-over-job job-store job)))
        (do
          (error e (format "Job %s failed" (:job-id job)))
          (finish worker "failed"))))))

(defn start-job
  "Runs the job in the background from its cursor."
  [{:keys [running-jobs] :as system} {:keys [job-id owner concept-type] :as job}]
  ;; Added here rather than on the new thread, so the lease is renewed from the start.
  (swap! running-jobs assoc owner job)
  (log-event {:event "job-started" :request-id job-id :concept-type concept-type
              :scan-provider (:scan-provider job) :scan-cursor (:scan-cursor job)})
  (future
    (try
      (run (assoc system :job job :checked-in-at (atom (now-ms)) :failures (atom 0)))
      (catch Throwable e
        ;; Another task takes the job over once its lease lapses.
        (error e (format "Couldn't update job %s" job-id)))
      (finally
        (swap! running-jobs dissoc owner)))))

(defn- renew-leases
  [{:keys [job-store running-jobs]}]
  (doseq [job (vals @running-jobs)]
    (try
      (jobs/update-running-job job-store job {})
      (catch Exception e
        (warn e (format "Couldn't renew the lease of job %s" (:job-id job)))))))

(defn- take-over
  [{:keys [job-store] :as system} lapsed-job]
  (when-let [job (jobs/claim-job job-store lapsed-job)]
    (start-job system job)))

(defn- take-over-lapsed-jobs
  [{:keys [job-store] :as system}]
  (try
    (doseq [job (jobs/find-lapsed-jobs job-store)]
      (try
        (take-over system job)
        (catch Exception e
          (error e (format "Couldn't take over job %s" (:job-id job))))))
    (catch Exception e
      (error e "Couldn't look for jobs whose lease lapsed"))))

(defn start-lease-keeper
  "Renews the leases of this task's jobs and takes over lapsed ones, five times per lease."
  [{:keys [stop-signal] :as system}]
  (future
    (while (not (realized? stop-signal))
      (renew-leases system)
      (take-over-lapsed-jobs system)
      (deref stop-signal (quot (* 60000 (config/reindexer-lease-minutes)) 5) nil))))

(defn stop
  "Stops the task's workers at their next batch and waits for them."
  [{:keys [stop-signal running-jobs]}]
  (deliver stop-signal true)
  (let [deadline (+ (now-ms) stop-timeout-ms)]
    (while (and (seq @running-jobs) (< (now-ms) deadline))
      (Thread/sleep 100))))
