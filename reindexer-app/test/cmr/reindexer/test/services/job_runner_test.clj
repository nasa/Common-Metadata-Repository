(ns cmr.reindexer.test.services.job-runner-test
  (:require
   [clj-time.core :as t]
   [clojure.test :refer [deftest is testing]]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.concept-scan :as concept-scan]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.data.memory-job-store :as memory-job-store]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.jobs :as jobs]
   [cmr.reindexer.services.throttle :as throttle])
  (:import
   (java.util.concurrent Semaphore)))

(def ^:private green
  {:collections "green" :granules "green"})

(def ^:private granule-tables
  "Map of provider to its granule table, a map of id to concept id. Windows cover 10 ids."
  {"PROV1" {1 "G1-PROV1"
            2 "G2-PROV1"
            3 "G1-PROV1"
            4 "G3-PROV1"
            12 "G4-PROV1"
            ;; Past a gap wider than a window
            50 "G5-PROV1"}
   "PROV2" {1 "G6-PROV2"}})

(defn- ids-from
  [provider start-id]
  (sort (filter #(>= % start-id) (keys (granule-tables (:provider-id provider))))))

(defn- create-system
  []
  (merge {:job-store (memory-job-store/create-job-store)
          :throttle (throttle/create-throttle 1000000)}
         (job-runner/create-runner)
         ;; With a single slot, a job that didn't release it would block its own retry.
         {:granule-scan-slots (Semaphore. 1)}))

(defn- fail-times
  "Returns a function that throws the first n times it is called."
  [n message]
  (let [remaining (atom n)]
    (fn []
      (when (nat-int? (swap! remaining dec))
        (throw (Exception. message))))))

(defn- run-job
  "Runs the job until its worker stops, in batches of 2 concepts. Options:
  * :index - called with the concept ids of each batch before it counts as indexed
  * :health - returns the health of Elasticsearch
  * :max-failures - failures in a row after which the job fails
  * :get-provider - replaces providers/get-provider
  Returns the :job record, the ids :probed from and the :batches indexed."
  [{:keys [job-store] :as system} job {:keys [index health max-failures get-provider]
                                       :or {index (constantly nil)
                                            health (constantly green)
                                            max-failures 100
                                            get-provider (fn [_db provider-id] {:provider-id provider-id})}}]
  (let [probed (atom [])
        batches (atom [])]
    (with-redefs [job-runner/check-in-ms 0
                  job-runner/retry-waits [1]
                  job-runner/max-failures max-failures
                  config/reindexer-id-range-chunk-size (constantly 10)
                  config/reindexer-page-size (constantly 2)
                  config/reindexer-index-batch-size (constantly 2)
                  providers/get-provider get-provider
                  es-health/get-health (fn [_system] (health))
                  concept-scan/find-next-id (fn [_db provider start-id _dates]
                                              (swap! probed conj start-id)
                                              (first (ids-from provider start-id)))
                  concept-scan/find-granules-in-window
                  (fn [_db provider start-id end-id _dates]
                    (map (granule-tables (:provider-id provider))
                         (take-while #(< % end-id) (ids-from provider start-id))))
                  concept-indexer/with-fresh-caches (fn [system _concept-type]
                                                      (assoc system :fresh-caches? true))
                  concept-indexer/index-concepts
                  (fn [{:keys [fresh-caches?]} concept-type provider concept-ids]
                    (is fresh-caches?)
                    (index concept-ids)
                    (swap! batches conj [concept-type (:provider-id provider) concept-ids])
                    {:loaded (count concept-ids) :failed 0 :conflicts 0})]
      (is (not= ::timeout (deref (job-runner/start-job system job) 10000 ::timeout)))
      {:job (jobs/get-job job-store (:job-id job))
       :probed @probed
       :batches @batches})))

(defn- create-provider-job
  [{:keys [job-store]}]
  (jobs/create-job job-store {:concept-type "granules-by-providers"
                              :providers-requested ["PROV1" "PROV2"]}))

(def ^:private all-batches
  [[:granule "PROV1" ["G1-PROV1" "G2-PROV1"]]
   [:granule "PROV1" ["G3-PROV1"]]
   [:granule "PROV1" ["G4-PROV1"]]
   [:granule "PROV1" ["G5-PROV1"]]
   [:granule "PROV2" ["G6-PROV2"]]])

(def ^:private completed
  {:status "completed" :total-dispatched 6})

(defn- outcome
  [job]
  (select-keys job [:status :total-dispatched]))

(deftest provider-scan-test
  (let [system (create-system)
        {:keys [job probed batches]} (run-job system (create-provider-job system) {})]
    (testing "indexes each window's granules once"
      (is (= all-batches batches))
      (is (= {:status "completed" :total-dispatched 6 :providers-done #{"PROV1" "PROV2"}}
             (select-keys job [:status :total-dispatched :providers-done :scan-cursor :scan-provider])))
      (is (empty? @(:running-jobs system))))
    (testing "probes only at the start and after empty windows"
      ;; PROV1's empty windows start at 21 and 60, PROV2's at 11.
      (is (= [0 31 70 0 21] probed)))))

(deftest failure-test
  (let [fail-on (fn [concept-id failures]
                  (let [fail (fail-times failures "Elasticsearch is down")]
                    (fn [concept-ids]
                      (when (some #{concept-id} concept-ids)
                        (fail)))))]
    (testing "a job continues from its last window after a failure and counts nothing twice"
      (let [system (create-system)
            {:keys [job batches]} (run-job system (create-provider-job system)
                                           {:index (fail-on "G3-PROV1" 2)})]
        (is (= (concat (repeat 3 (first all-batches)) (rest all-batches)) batches))
        (is (= completed (outcome job)))
        (is (= "java.lang.Exception: Elasticsearch is down" (:last-error job)))))
    (testing "failures with progress in between don't add up"
      (let [system (create-system)
            fail-first (fail-on "G1-PROV1" 1)
            fail-last (fail-on "G5-PROV1" 1)
            {:keys [job]} (run-job system (create-provider-job system)
                                   {:index (fn [concept-ids]
                                             (fail-first concept-ids)
                                             (fail-last concept-ids))
                                    :max-failures 2})]
        (is (= completed (outcome job)))))
    (testing "a failed job can be resumed where it stopped"
      (let [{:keys [job-store] :as system} (create-system)
            {:keys [job]} (run-job system (create-provider-job system)
                                   {:index (fail-on "G4-PROV1" 1) :max-failures 1})]
        (is (= {:status "failed" :total-dispatched 3 :scan-provider "PROV1" :scan-cursor 11}
               (select-keys job [:status :total-dispatched :scan-provider :scan-cursor])))
        (let [{:keys [job batches]} (run-job system (jobs/resume-job job-store (:job-id job)) {})]
          (is (= (drop 2 all-batches) batches))
          (is (= completed (outcome job))))))))

(deftest job-store-failure-test
  (testing "a job isn't marked as failed when the job store fails while completing it"
    (let [system (create-system)
          job (create-provider-job system)
          finish-job jobs/finish-job
          fail (fail-times 1 "The job store is down")
          attempted-statuses (atom [])]
      (with-redefs [jobs/finish-job (fn [store job status]
                                      (swap! attempted-statuses conj status)
                                      (fail)
                                      (finish-job store job status))]
        (is (= completed (outcome (:job (run-job system job {})))))
        (is (= ["completed" "completed"] @attempted-statuses)))))
  (testing "a window whose cursor couldn't be saved isn't counted twice"
    (let [system (create-system)
          job (create-provider-job system)
          update-running-job jobs/update-running-job
          fail (fail-times 1 "The job store is down")]
      (with-redefs [jobs/update-running-job (fn [store job changes]
                                              (when (= 11 (get-in changes [:set :scan-cursor]))
                                                (fail))
                                              (update-running-job store job changes))]
        (let [{:keys [job]} (run-job system job {})]
          (is (= completed (outcome job)))
          (is (= "java.lang.Exception: The job store is down" (:last-error job))))))))

(deftest pause-test
  (let [{:keys [job-store] :as system} (create-system)
        {:keys [job-id] :as job} (create-provider-job system)
        {:keys [job batches]} (run-job system job {:index (fn [concept-ids]
                                                            (when (some #{"G4-PROV1"} concept-ids)
                                                              (jobs/pause-job job-store job-id)))})]
    (testing "a paused job stops without saving the window it was in"
      (is (= (take 3 all-batches) batches))
      (is (= {:status "paused" :total-dispatched 3 :scan-cursor 11}
             (select-keys job [:status :total-dispatched :scan-cursor]))))
    (testing "a resumed job repeats that window"
      (let [{:keys [job batches]} (run-job system (jobs/resume-job job-store job-id) {})]
        (is (= (drop 2 all-batches) batches))
        (is (= completed (outcome job)))))))

(deftest stop-test
  (testing "a stopping task hands its job over to the next one"
    (let [{:keys [job-store] :as system} (create-system)
          {:keys [job batches]} (run-job system (create-provider-job system)
                                         {:index (fn [_] (deliver (:stop-signal system) true))})]
      (is (= 1 (count batches)))
      (is (= "running" (:status job)))
      (is (= [(:job-id job)] (map :job-id (jobs/find-lapsed-jobs job-store))))))
  (testing "a failing job is also handed over when the task stops"
    (let [{:keys [job-store] :as system} (create-system)
          {:keys [job]} (run-job system (create-provider-job system)
                                 {:get-provider (fn [& _]
                                                  (deliver (:stop-signal system) true)
                                                  (throw (Exception. "The database is down")))})]
      (is (= "running" (:status job)))
      (is (= [(:job-id job)] (map :job-id (jobs/find-lapsed-jobs job-store)))))))

(deftest lease-test
  (testing "a running job's lease is renewed"
    (let [{:keys [job-store running-jobs] :as system} (create-system)
          {:keys [job-id owner] :as job} (create-provider-job system)
          later (t/plus (time-keeper/now) (t/minutes 6))]
      (swap! running-jobs assoc owner job)
      (with-redefs [time-keeper/now (constantly later)]
        (is (= [job-id] (map :job-id (jobs/find-lapsed-jobs job-store))))
        (#'job-runner/renew-leases system)
        (is (empty? (jobs/find-lapsed-jobs job-store))))))
  (testing "a lapsed job is taken over, even if another one can't be claimed"
    (let [{:keys [job-store] :as system} (create-system)
          claim-job jobs/claim-job
          fail (fail-times 1 "The job store is down")
          started (atom [])]
      (doseq [provider-id ["PROV1" "PROV2"]]
        (jobs/hand-over-job job-store (jobs/create-job job-store {:concept-type "granules-by-provider"
                                                                  :providers-requested [provider-id]})))
      (with-redefs [job-runner/start-job (fn [_system job] (swap! started conj job))
                    jobs/claim-job (fn [store job]
                                     (fail)
                                     (claim-job store job))]
        (#'job-runner/take-over-lapsed-jobs system))
      (is (= 1 (count @started))))))

(deftest es-health-test
  (testing "waits for green clusters before each batch"
    (let [system (create-system)
          ;; The clusters turn yellow for two checks after every batch.
          yellow-checks (atom 2)
          green-at-index (atom [])
          {:keys [job]} (run-job system (create-provider-job system)
                                 {:health #(if (neg? (swap! yellow-checks dec))
                                             green
                                             (assoc green :granules "yellow"))
                                  :index (fn [_]
                                           (swap! green-at-index conj (neg? @yellow-checks))
                                           (reset! yellow-checks 2))})]
      (is (= completed (outcome job)))
      (is (= (repeat (count all-batches) true) @green-at-index)))))

(deftest rate-limit-test
  (testing "every batch counts against the rate limit"
    (let [system (create-system)
          counts (atom [])]
      (with-redefs [throttle/request (fn [_throttle n _now-ms]
                                       (swap! counts conj n)
                                       0)]
        (run-job system (create-provider-job system) {}))
      (is (= [2 1 1 1 1] @counts)))))

(deftest concept-type-scan-test
  (testing "a page is split by provider"
    (let [{:keys [job-store] :as system} (create-system)
          pages {nil ["TL1-PROV1" "TL2-PROV2"]
                 "TL2-PROV2" ["TL3-PROV1"]}]
      (with-redefs [concept-scan/find-concepts (fn [_db _provider concept-type cursor & _]
                                                 (is (= :tool concept-type))
                                                 (when-let [concept-ids (pages cursor)]
                                                   {:concept-ids concept-ids
                                                    :last-id (last concept-ids)}))]
        (let [{:keys [job batches]} (run-job system
                                             (jobs/create-job job-store {:concept-type "tools"})
                                             {})]
          (is (= [[:tool "PROV1" ["TL1-PROV1"]]
                  [:tool "PROV2" ["TL2-PROV2"]]
                  [:tool "PROV1" ["TL3-PROV1"]]]
                 batches))
          (is (= {:status "completed" :scan-cursor "TL3-PROV1"}
                 (select-keys job [:status :scan-cursor]))))))))

(deftest generics-scan-test
  (testing "documents whose type isn't approved are skipped"
    (let [{:keys [job-store] :as system} (create-system)]
      (with-redefs [concept-scan/find-concepts (fn [_db _provider _concept-type cursor & _]
                                                 (when-not cursor
                                                   {:concept-ids ["XX1-PROV1" "GRD1-PROV1"]
                                                    :last-id "XX1-PROV1"}))]
        (let [{:keys [job batches]} (run-job system
                                             (jobs/create-job job-store {:concept-type "generics"})
                                             {})]
          (is (= [[:grid "PROV1" ["GRD1-PROV1"]]] batches))
          (is (= "completed" (:status job))))))))

(deftest collections-scan-test
  (testing "providers with large collections get smaller batches"
    (let [{:keys [job-store] :as system} (create-system)
          job (jobs/create-job job-store {:concept-type "collections"
                                          :providers-requested ["PROV1" "PROV2"]})]
      (with-redefs [index-service/collection-large-file-provider-list (constantly ["PROV2"])
                    concept-scan/find-concepts (fn [_db {:keys [provider-id]} _concept-type cursor & _]
                                                 (when-not cursor
                                                   {:concept-ids (map #(str % "-" provider-id) ["C1" "C2"])
                                                    :last-id (str "C2-" provider-id)}))]
        (is (= [[:collection "PROV1" ["C1-PROV1" "C2-PROV1"]]
                [:collection "PROV2" ["C1-PROV2"]]
                [:collection "PROV2" ["C2-PROV2"]]]
               (:batches (run-job system job {}))))))))

(deftest collection-granules-scan-test
  (testing "the granules are read from the table of the collection's provider"
    (let [{:keys [job-store] :as system} (create-system)
          job (jobs/create-job job-store {:concept-type "granules-by-collection"
                                          :collection-id "C1-PROV1"})]
      (with-redefs [concept-scan/find-collection-granules
                    (fn [_db {:keys [provider-id]} collection-id cursor & _]
                      (when-not cursor
                        (is (= ["PROV1" "C1-PROV1"] [provider-id collection-id]))
                        {:concept-ids ["G1-PROV1"] :last-id "G1-PROV1"}))]
        (is (= [[:granule "PROV1" ["G1-PROV1"]]]
               (:batches (run-job system job {}))))))))
