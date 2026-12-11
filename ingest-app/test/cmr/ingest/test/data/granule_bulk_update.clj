(ns cmr.ingest.test.data.granule-bulk-update
  "This tests functions in bulk update data"
  (:require
   [clojure.test :refer :all]
   [cmr.common.util :as u :refer [are3]]
   [cmr.ingest.config :as config]
   [cmr.ingest.data.granule-bulk-update :as granule-bulk-update]))

(deftest generate-task-status-message
  (are3 [failed skipped total message]
    (is (= message (granule-bulk-update/generate-task-status-message failed skipped total)))
    "all complete successfully"
    0 0 10 "All granule updates completed successfully."

    "failures only"
    10 0 10 "Task completed with 10 FAILED out of 10 total granule update(s)."

    "skips only"
    0 10 10 "Task completed with 10 SKIPPED out of 10 total granule update(s)."

    "failures and skips"
    5 5 10 "Task completed with 5 FAILED and 5 SKIPPED out of 10 total granule update(s)."

    "failures, skips and updates"
    5 2 10 "Task completed with 5 FAILED, 2 SKIPPED and 3 UPDATED out of 10 total granule update(s)."

    "skips and updates"
    0 2 10 "Task completed with 2 SKIPPED and 8 UPDATED out of 10 total granule update(s)."

    "failures and updates"
    2 0 10 "Task completed with 2 FAILED and 8 UPDATED out of 10 total granule update(s)."))

(defn- delete-statuses
  "Deletes up to n granule statuses of the tasks from the fake store. Returns [store deleted]."
  [store task-ids n]
  (reduce (fn [[store total] task-id]
            (let [k (min (- n total) (get-in store [task-id :statuses]))]
              [(update-in store [task-id :statuses] - k) (+ total k)]))
          [store 0]
          task-ids))

(defn- run-cleanup
  "Runs the cleanup against a fake store of task id to status and granule status count, with a
  fake clock that each status batch moves forward by batch-ms. The status batch after
  cancel-after deletes times out. Returns the store left and the deletes made."
  [tasks {:keys [batch-size page-size max-run-seconds batch-ms stop? cancel-after]
          :or {batch-size 3 page-size 2 max-run-seconds 60 batch-ms 0 stop? (constantly false)}}]
  (let [store (atom tasks)
        deletes (atom [])
        clock (atom 0)]
    (with-redefs-fn
      {#'granule-bulk-update/now-ms #(deref clock)
       #'granule-bulk-update/old-task-id-page
       (fn [_db status _age n _timeout]
         (take n (for [[id task] @store :when (= status (:status task))] id)))
       #'granule-bulk-update/delete-granule-status-batch!
       (fn [_db task-ids n _timeout]
         (swap! clock + batch-ms)
         (when (= cancel-after (count @deletes))
           (throw (java.sql.SQLTimeoutException. "ORA-01013")))
         (let [[left deleted] (delete-statuses @store task-ids n)]
           (reset! store left)
           (swap! deletes conj [:statuses (vec task-ids) deleted])
           deleted))
       #'granule-bulk-update/delete-tasks!
       (fn [_db task-ids _timeout]
         (swap! store #(apply dissoc % task-ids))
         (swap! deletes conj [:tasks (vec task-ids)])
         (count task-ids))
       #'config/granule-bulk-cleanup-batch-size (constantly batch-size)
       #'config/granule-bulk-cleanup-page-size (constantly page-size)
       #'config/granule-bulk-cleanup-max-run-seconds (constantly max-run-seconds)}
      #(granule-bulk-update/cleanup-bulk-granule-tasks {} stop?))
    {:store @store :deletes @deletes}))

(deftest cleanup-bulk-granule-tasks-test
  (testing "deletes a page's statuses in batches, then its tasks, unfinished tasks first"
    (is (= {:store {}
            :deletes [[:statuses ["S"] 3] [:statuses ["S"] 0] [:tasks ["S"]]
                      [:statuses ["A" "B"] 3] [:statuses ["A" "B"] 1] [:tasks ["A" "B"]]
                      [:statuses ["C"] 2] [:tasks ["C"]]]}
           (run-cleanup (array-map "A" {:status "COMPLETE" :statuses 4}
                                   "B" {:status "COMPLETE" :statuses 0}
                                   "C" {:status "COMPLETE" :statuses 2}
                                   "S" {:status "IN_PROGRESS" :statuses 3})
                        {}))))

  (testing "stops at the run time limit and keeps the tasks until their statuses are gone"
    (is (= {:store {"A" {:status "COMPLETE" :statuses 8}}
            :deletes [[:statuses ["A"] 2] [:statuses ["A"] 2]]}
           (run-cleanup {"A" {:status "COMPLETE" :statuses 12}}
                        {:batch-size 2 :max-run-seconds 1 :batch-ms 600}))))

  (testing "stops when asked to"
    (let [calls (atom 0)]
      (is (= {:store {"A" {:status "COMPLETE" :statuses 9}}
              :deletes [[:statuses ["A"] 3]]}
             (run-cleanup {"A" {:status "COMPLETE" :statuses 12}}
                          {:stop? #(> (swap! calls inc) 2)})))))

  (testing "ends normally when a statement times out at the run time limit"
    (is (= {:store {"A" {:status "COMPLETE" :statuses 9}}
            :deletes [[:statuses ["A"] 3]]}
           (run-cleanup {"A" {:status "COMPLETE" :statuses 12}} {:cancel-after 1}))))

  (testing "rejects settings out of range"
    (is (thrown? IllegalArgumentException (run-cleanup {} {:batch-size 0})))
    (is (thrown? IllegalArgumentException (run-cleanup {} {:max-run-seconds 0})))
    (is (thrown? IllegalArgumentException (run-cleanup {} {:page-size 1001})))
    (is (thrown? IllegalArgumentException
                 (with-redefs [config/granule-bulk-cleanup-batch-pause-ms (constantly -1)]
                   (run-cleanup {} {}))))))
