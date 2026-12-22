(ns cmr.reindexer.data.memory-job-store
  "Keeps job records in memory, for tests and for running without DynamoDB."
  (:require
   [clojure.set :as set]
   [cmr.reindexer.data.job-store :as job-store]))

(defn- expected?
  [job expected]
  (and job (every? (fn [[field values]] (contains? values (get job field))) expected)))

(defn- change-job
  [job {fields-to-set :set fields-to-add :add fields-to-remove :remove}]
  (as-> (merge job fields-to-set) job
    (merge-with set/union job fields-to-add)
    (apply dissoc job fields-to-remove)))

(defrecord MemoryJobStore [jobs]
  job-store/JobStore
  (save-job
    [_ job]
    (swap! jobs assoc (:job-id job) job)
    nil)

  (get-job
    [_ job-id]
    (get @jobs job-id))

  (find-jobs
    [_ status limit]
    (cond->> (vals @jobs)
      status (filter #(= status (:status %)))
      limit (take limit)))

  (update-job
    [_ job-id expected changes]
    (let [[before after] (swap-vals! jobs (fn [jobs]
                                            (if (expected? (get jobs job-id) expected)
                                              (update jobs job-id change-job changes)
                                              jobs)))]
      (when (expected? (get before job-id) expected)
        (get after job-id))))

  (delete-job
    [_ job-id]
    (swap! jobs dissoc job-id)
    nil))

(defn create-job-store
  []
  (->MemoryJobStore (atom {})))
