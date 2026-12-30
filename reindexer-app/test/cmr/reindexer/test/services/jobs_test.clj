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
  "Returns a store that passes each find-jobs and update-job call to the given hook, as a function that
  makes the call."
  [store {:keys [find-jobs update-job] :or {find-jobs #(%) update-job #(%)}}]
  ;; with-redefs doesn't reliably replace protocol functions.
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
    (testing "a second job for the same provider is refused and not saved"
      (is (= :conflict (error-type #(create-job store "PROV2"))))
      (is (= [job] (job-store/find-jobs store nil nil))))
    (testing "a job isn't saved when the overlap check fails"
      (let [failing-store (with-hooks store {:find-jobs (fn [_] (throw (Exception. "The job store is down")))})]
        (is (thrown? Exception (create-job failing-store "PROV3"))))
      (is (= [job] (job-store/find-jobs store nil nil))))
    (testing "a provider the running job has finished can be started"
      (jobs/update-running-job store job {:add {:providers-done #{"PROV1"}}})
      (is (nil? (error-type #(create-job store "PROV1")))))
    (testing "jobs that aren't split by provider"
      (let [create-job-twice (fn [fields]
                               (jobs/create-job store fields)
                               (error-type #(jobs/create-job store fields)))]
        (is (= :conflict (create-job-twice {:concept-type "tools"})))
        (is (= :conflict (create-job-twice {:concept-type "granules-by-collection"
                                            :collection-id "C1-PROV1"})))))))

(deftest pause-and-resume-test
  (let [store (memory-job-store/create-job-store)
        {:keys [job-id] :as job} (create-job store "PROV1")]
    (jobs/update-running-job store job {:set {:scan-provider "PROV1" :scan-cursor 20001}})
    (testing "a paused job expires, and its worker can't update it"
      (let [paused (jobs/pause-job store job-id)]
        (is (= "paused" (:status paused)))
        (is (:ttl paused)))
      (is (nil? (jobs/update-running-job store job {:set {:scan-cursor 40001}}))))
    (testing "a paused job can't be resumed while another job does the same work"
      (let [other (create-job store "PROV1")]
        (is (= :conflict (error-type #(jobs/resume-job store job-id))))
        (let [{:keys [status ttl]} (jobs/get-job store job-id)]
          (is (= "paused" status))
          (is ttl))
        (jobs/cancel-job store (:job-id other))))
    (testing "a resumed job keeps its cursor, gets a new owner and no longer expires"
      (let [resumed (jobs/resume-job store job-id)]
        (is (= {:status "running" :scan-cursor 20001} (select-keys resumed [:status :scan-cursor :ttl])))
        (is (nil? (jobs/update-running-job store job {})))
        (testing "a failed job can be resumed, and no longer expires"
          (is (:ttl (jobs/finish-job store resumed "failed")))
          (is (= {:status "running" :scan-cursor 20001}
                 (select-keys (jobs/resume-job store job-id) [:status :scan-cursor :ttl]))))))
    (testing "a cancelled job can't be resumed"
      (jobs/cancel-job store job-id)
      (is (= :conflict (error-type #(jobs/resume-job store job-id)))))
    (testing "an unknown job"
      (is (= :not-found (error-type #(jobs/pause-job store "missing")))))))

(deftest repeated-update-test
  (testing "a pause or resume that the AWS client sends twice succeeds"
    (let [store (with-hooks (memory-job-store/create-job-store)
                  {:update-job (fn [call] (call) (call))})
          {:keys [job-id]} (create-job store "PROV1")]
      (is (= "paused" (:status (jobs/pause-job store job-id))))
      (is (= "running" (:status (jobs/resume-job store job-id)))))))

(deftest cancel-during-resume-test
  (testing "a job cancelled while its resume is refused stays cancelled"
    (let [store (memory-job-store/create-job-store)
          {:keys [job-id]} (create-job store "PROV1")
          cancelling-store (with-hooks store {:find-jobs (fn [call]
                                                           (jobs/cancel-job store job-id)
                                                           (call))})]
      (jobs/pause-job store job-id)
      (create-job store "PROV1")
      (is (= :conflict (error-type #(jobs/resume-job cancelling-store job-id))))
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
      (testing "only a running job whose lease wasn't renewed can be taken over, and only once"
        (is (= [(:job-id lapsed)] (find-lapsed-ids)))
        (is (jobs/claim-job store lapsed))
        (is (nil? (jobs/claim-job store lapsed)))
        (is (empty? (find-lapsed-ids)))
        (is (nil? (jobs/update-running-job store lapsed {}))))
      (testing "a job that is handed over can be taken over right away"
        (jobs/hand-over-job store renewed)
        (is (= [(:job-id renewed)] (find-lapsed-ids))))
      (testing "a job without an owner is left alone"
        (job-store/save-job store (dissoc lapsed :owner))
        (is (= [(:job-id renewed)] (find-lapsed-ids)))))))

(deftest describe-job-test
  (let [store (memory-job-store/create-job-store)
        job (at-minute 0 (create-job store "PROV1" "PROV2"))
        updated (at-minute 2 (jobs/update-running-job store job {:set {:total-dispatched 3000
                                                                       :active-ms 120000}
                                                                 :add {:providers-done #{"PROV1"}}}))]
    (at-minute 8
      (is (= {:elapsed-seconds 480
              :heartbeat-age-seconds 360
              :lease-lapsed true
              :avg-dispatch-rate-per-minute 1500
              :providers-remaining ["PROV2"]}
             (select-keys (jobs/describe-job updated)
                          [:elapsed-seconds :heartbeat-age-seconds :lease-lapsed
                           :avg-dispatch-rate-per-minute :providers-remaining]))))))
