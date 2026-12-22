(ns cmr.reindexer.services.jobs
  "Creates job records and moves them between statuses. A running job has an owner, the worker that is
  doing it. A worker's updates fail once the job has another status or owner, which is how it learns to
  stop."
  (:require
   [clj-time.coerce :as c]
   [clj-time.core :as t]
   [clj-time.format :as f]
   [clojure.set :as set]
   [clojure.string :as string]
   [cmr.common.services.errors :as errors]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.common.util :as util]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.job-store :as job-store])
  (:import
   (java.net InetAddress)
   (java.util UUID)))

(def ^:private days-to-keep
  "How long a job that ended stays in the table."
  30)

(defn format-time
  [date-time]
  (f/unparse (f/formatters :date-time-no-ms) date-time))

(defn- now
  []
  (format-time (time-keeper/now)))

(defn- new-owner
  []
  (str (.getHostName (InetAddress/getLocalHost)) "/" (UUID/randomUUID)))

(defn- ended-fields
  []
  {:completed-at (now)
   :ttl (c/to-epoch (t/plus (time-keeper/now) (t/days days-to-keep)))})

(defn provider-scan?
  "Returns true if the job walks the granule tables of its providers."
  [{:keys [concept-type]}]
  (contains? #{"granules" "granules-by-provider" "granules-by-providers"} concept-type))

(defn granule-scan?
  [{:keys [concept-type] :as job}]
  (or (provider-scan? job) (= "granules-by-collection" concept-type)))

(defn remaining-providers
  [{:keys [providers-requested providers-done]}]
  (vec (remove (set providers-done) providers-requested)))

(defn- targets
  "Returns what the job still has to reindex. Two running jobs can't share any of it."
  [{:keys [concept-type collection-id] :as job}]
  (cond
    (provider-scan? job) (set (remaining-providers job))
    collection-id #{collection-id}
    :else #{concept-type}))

(defn- check-overlap
  "Throws a 409 when another running job already covers part of the job. Call it after saving the job as
  running, so that of two jobs started at once at least one sees the other. If it throws, calls undo to
  take that back; the job would start by itself once its lease lapsed."
  [store {:keys [job-id] :as job} undo]
  (try
    (doseq [other (job-store/find-jobs store "running" nil)
            :when (not= job-id (:job-id other))
            :let [shared (set/intersection (targets job) (targets other))]
            :when (seq shared)]
      (errors/throw-service-error
       :conflict (format "Job %s is already reindexing %s"
                         (:job-id other) (string/join ", " (sort shared)))))
    (catch Exception e
      (undo)
      (throw e))))

(defn- new-job
  [fields]
  (util/remove-nil-keys
   (merge {:job-id (str (UUID/randomUUID))
           :started-at (now)
           :last-heartbeat (now)
           :total-dispatched 0
           :total-failed 0
           :total-conflicts 0}
          fields)))

(defn create-job
  "Saves a new running job with the given fields and returns it. Throws a 409 when it overlaps another
  running job."
  [store fields]
  (let [job (new-job (merge fields {:status "running" :owner (new-owner)}))]
    (job-store/save-job store job)
    (check-overlap store job #(job-store/delete-job store (:job-id job)))
    job))

(defn save-completed-job
  "Saves a job for work that is already done, and returns it."
  [store fields]
  (let [job (new-job (merge fields {:status "completed"} (ended-fields)))]
    (job-store/save-job store job)
    job))

(defn get-job
  "Returns the job, or throws a 404 when it doesn't exist."
  [store job-id]
  (or (job-store/get-job store job-id)
      (errors/throw-service-error :not-found (format "Job not found: %s" job-id))))

(defn- change-status
  "Moves the job from one of the given statuses to another. Throws a 409 when it has a different one."
  [store job-id from-statuses {new-values :set :as changes}]
  (or (job-store/update-job store job-id {:status from-statuses} changes)
      (let [{:keys [status] :as job} (get-job store job-id)]
        ;; The AWS client can send an update twice. The second one finds the job already changed.
        (if (= new-values (select-keys job (keys new-values)))
          job
          (errors/throw-service-error
           :conflict (format "Job %s is %s; it has to be %s" job-id status
                             (string/join " or " (sort from-statuses))))))))

(defn pause-job
  "Stops a running job until it is resumed."
  [store job-id]
  (change-status store job-id #{"running"} {:set {:status "paused"}}))

(defn cancel-job
  "Ends a job for good."
  [store job-id]
  (change-status store job-id #{"running" "paused"} {:set (merge {:status "cancelled"} (ended-fields))}))

(defn resume-job
  "Sets a paused or failed job to running again, and returns it. It goes on from its cursor. Throws a
  409 when it overlaps another running job."
  [store job-id]
  (let [{:keys [status] :as job} (get-job store job-id)
        resumed (change-status store job-id #{"paused" "failed"}
                               {:set {:status "running" :owner (new-owner) :last-heartbeat (now)}
                                :remove [:completed-at :ttl :last-error]})]
    (check-overlap store resumed
                   #(job-store/update-job
                     store job-id {:status #{"running"} :owner #{(:owner resumed)}}
                     {:set (merge {:status status} (select-keys job [:completed-at :ttl :last-error]))}))
    resumed))

(defn update-running-job
  "Changes a job on behalf of its owner and renews its lease. Returns the job, or nil when it is no
  longer running or has another owner."
  [store {:keys [job-id owner]} changes]
  (job-store/update-job store job-id {:status #{"running"} :owner #{owner}}
                        (update changes :set #(merge {:last-heartbeat (now)} %))))

(defn finish-job
  "Marks the owner's job as completed or failed. Returns nil when the job is no longer the owner's."
  [store job status]
  (update-running-job store job {:set (merge {:status status} (ended-fields))}))

(defn hand-over-job
  "Lets another task take over the owner's job right away, by making its lease look lapsed."
  [store job]
  (let [lapsed (t/minus (time-keeper/now) (t/minutes (inc (config/reindexer-lease-minutes))))]
    (update-running-job store job {:set {:last-heartbeat (format-time lapsed)}})))

(defn- seconds-since
  [time-string]
  (- (c/to-epoch (time-keeper/now)) (c/to-epoch (f/parse time-string))))

(defn- lease-lapsed?
  [{:keys [last-heartbeat]}]
  (> (seconds-since last-heartbeat) (* 60 (config/reindexer-lease-minutes))))

(defn find-lapsed-jobs
  "Returns the running jobs whose owners stopped renewing their lease."
  [store]
  ;; Jobs the Python reindexer left running have no owner. They mustn't start by themselves.
  (filter (every-pred :owner lease-lapsed?) (job-store/find-jobs store "running" nil)))

(defn claim-job
  "Takes over a lapsed job and returns it, or nil when another task did so first."
  [store {:keys [job-id owner last-heartbeat]}]
  (job-store/update-job store job-id
                        {:status #{"running"} :owner #{owner} :last-heartbeat #{last-heartbeat}}
                        {:set {:owner (new-owner) :last-heartbeat (now)}}))

(defn describe-job
  "Returns the job with the fields worked out for the API."
  [{:keys [status started-at completed-at last-heartbeat total-dispatched active-ms] :as job}]
  (util/remove-nil-keys
   (merge (dissoc job :ttl :active-ms)
          {:elapsed-seconds (- (seconds-since started-at)
                               (if completed-at (seconds-since completed-at) 0))
           :heartbeat-age-seconds (seconds-since last-heartbeat)
           :lease-lapsed (when (= "running" status) (lease-lapsed? job))
           ;; Leaves out the time a job was paused, failed or waiting for a new owner.
           :avg-dispatch-rate-per-minute (when (and active-ms (pos? active-ms))
                                           (quot (* 60000 total-dispatched) active-ms))
           :providers-remaining (when (:providers-requested job)
                                  (remaining-providers job))})))
