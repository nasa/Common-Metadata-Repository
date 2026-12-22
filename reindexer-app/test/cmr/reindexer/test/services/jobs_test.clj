(ns cmr.reindexer.test.services.jobs-test
  (:require
   [clj-time.core :as t]
   [clojure.test :refer [deftest is testing]]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.reindexer.data.job-store :as job-store]
   [cmr.reindexer.data.memory-job-store :as memory-job-store]
   [cmr.reindexer.services.jobs :as jobs]))

(def ^:private start-time
  (t/date-time 2026 12 10))

(defmacro ^:private at-minute
  "Runs the body the given number of minutes after the start time."
  [minute & body]
  `(with-redefs [time-keeper/now (constantly (t/plus start-time (t/minutes ~minute)))]
     ~@body))

(defn- error-type
  "Returns the type of the service error f throws, or nil."
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:type (ex-data e)))))

(defn- create-job
  [store & provider-ids]
  (jobs/create-job store {:concept-type "granules-by-providers" :providers-requested provider-ids}))

(defn- with-hooks
  "Returns the store with its find-jobs and update-job going through the given functions, which are
  passed a function that makes the call. with-redefs doesn't reliably replace a protocol's functions."
  [store {:keys [find-jobs update-job] :or {find-jobs #(%) update-job #(%)}}]
  (reify job-store/JobStore
    (save-job [_ job] (job-store/save-job store job))
    (get-job [_ job-id] (job-store/get-job store job-id))
    (find-jobs [_ status limit] (find-jobs #(job-store/find-jobs store status limit)))
    (update-job [_ job-id expected changes]
      (update-job #(job-store/update-job store job-id expected changes)))
    (delete-job [_ job-id] (job-store/delete-job store job-id))))

(deftest overlapping-jobs-test
  (let [store (memory-job-store/create-job-store)
        job (create-job store "PROV1" "PROV2")]
    (testing "a provider that a running job still has to do can't be started, and leaves no job behind"
      (is (= :conflict (error-type #(create-job store "PROV2"))))
      (is (= [job] (job-store/find-jobs store nil nil))))
    (testing "a job whose check fails is not left behind to start later"
      (let [failing-store (with-hooks store {:find-jobs (fn [_] (throw (Exception. "It is down")))})]
        (is (thrown? Exception (create-job failing-store "PROV3"))))
      (is (= [job] (job-store/find-jobs store nil nil))))
    (testing "a provider that it already did can"
      (jobs/update-running-job store job {:add {:providers-done #{"PROV1"}}})
      (is (nil? (error-type #(create-job store "PROV1")))))))

(deftest pause-and-resume-test
  (let [store (memory-job-store/create-job-store)
        {:keys [job-id] :as job} (create-job store "PROV1")]
    (jobs/update-running-job store job {:set {:scan-provider "PROV1" :scan-cursor 20001}})
    (testing "a paused job's worker can't update it any more"
      (is (= "paused" (:status (jobs/pause-job store job-id))))
      (is (nil? (jobs/update-running-job store job {:set {:scan-cursor 40001}}))))
    (testing "it can't be resumed while another job is doing the same work, and stays paused"
      (let [other (create-job store "PROV1")]
        (is (= :conflict (error-type #(jobs/resume-job store job-id))))
        (is (= "paused" (:status (jobs/get-job store job-id))))
        (jobs/cancel-job store (:job-id other))))
    (testing "resuming keeps the cursor, and gives it a new owner so the old worker can't go on"
      (let [resumed (jobs/resume-job store job-id)]
        (is (= ["running" 20001] ((juxt :status :scan-cursor) resumed)))
        (is (nil? (jobs/update-running-job store job {})))
        (testing "a failed job can be resumed too, and doesn't expire then"
          (is (:ttl (jobs/finish-job store resumed "failed")))
          (is (= ["running" 20001 nil]
                 ((juxt :status :scan-cursor :ttl) (jobs/resume-job store job-id)))))))
    (testing "a cancelled job can't be"
      (jobs/cancel-job store job-id)
      (is (= :conflict (error-type #(jobs/resume-job store job-id)))))
    (is (= :not-found (error-type #(jobs/pause-job store "missing"))))))

(deftest resume-race-test
  (let [store (memory-job-store/create-job-store)
        {:keys [job-id]} (create-job store "PROV1")]
    (testing "a pause or resume that the AWS client sends twice succeeds"
      (let [resending-store (with-hooks store {:update-job (fn [call] (call) (call))})]
        (is (= "paused" (:status (jobs/pause-job resending-store job-id))))
        (is (= "running" (:status (jobs/resume-job resending-store job-id))))))
    (testing "a job cancelled while its resume is refused stays cancelled"
      (jobs/pause-job store job-id)
      (create-job store "PROV1")
      (let [cancelling-store (with-hooks store {:find-jobs (fn [call]
                                                             (jobs/cancel-job store job-id)
                                                             (call))})]
        (is (= :conflict (error-type #(jobs/resume-job cancelling-store job-id)))))
      (is (= "cancelled" (:status (jobs/get-job store job-id)))))))

(deftest claim-job-test
  (let [store (memory-job-store/create-job-store)
        [lapsed renewed paused] (at-minute 0 (mapv #(create-job store %) ["PROV1" "PROV2" "PROV3"]))
        find-lapsed-ids #(map :job-id (jobs/find-lapsed-jobs store))]
    (at-minute 4
      (jobs/update-running-job store renewed {})
      (jobs/pause-job store (:job-id paused))
      (is (empty? (find-lapsed-ids))))
    (at-minute 6
      (testing "only running jobs whose lease wasn't renewed can be taken over, once"
        (is (= [(:job-id lapsed)] (find-lapsed-ids)))
        (is (jobs/claim-job store lapsed))
        (is (nil? (jobs/claim-job store lapsed)))
        (is (empty? (find-lapsed-ids)))
        (is (nil? (jobs/update-running-job store lapsed {}))))
      (testing "a job that was handed over can be taken over right away"
        (jobs/hand-over-job store renewed)
        (is (= [(:job-id renewed)] (find-lapsed-ids))))
      (testing "a job of the Python reindexer is left alone"
        (job-store/save-job store (dissoc lapsed :owner))
        (is (= [(:job-id renewed)] (find-lapsed-ids)))))))

(deftest describe-job-test
  (let [store (memory-job-store/create-job-store)
        job (at-minute 0 (create-job store "PROV1" "PROV2"))
        updated (at-minute 2 (jobs/update-running-job store job {:set {:total-dispatched 3000
                                                                       :active-ms 60000}
                                                                 :add {:providers-done #{"PROV1"}}}))]
    (at-minute 8
      (is (= {:elapsed-seconds 480
              :heartbeat-age-seconds 360
              :lease-lapsed true
              :avg-dispatch-rate-per-minute 3000
              :providers-remaining ["PROV2"]}
             (select-keys (jobs/describe-job updated)
                          [:elapsed-seconds :heartbeat-age-seconds :lease-lapsed
                           :avg-dispatch-rate-per-minute :providers-remaining]))))))
