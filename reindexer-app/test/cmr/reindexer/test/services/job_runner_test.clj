(ns cmr.reindexer.test.services.job-runner-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.concept-scan :as concept-scan]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.data.memory-job-store :as memory-job-store]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.jobs :as jobs]
   [cmr.reindexer.services.throttle :as throttle]))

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
         (job-runner/create-runner)))

(defn- run-job
  "Runs the job to its end, in batches of 2 concepts. index is called for each batch before it counts as
  indexed. Returns the job record, the ids :probed from and the :batches indexed."
  [{:keys [job-store] :as system} job {:keys [index health max-failures get-provider]
                                       :or {index (constantly nil)
                                            get-provider (fn [_db provider-id] {:provider-id provider-id})
                                            health (constantly green)
                                            max-failures 100}}]
  (let [probed (atom [])
        batches (atom [])]
    (with-redefs-fn
      {#'job-runner/check-in-ms 0
       #'job-runner/retry-waits [1]
       #'job-runner/max-failures max-failures
       #'config/reindexer-id-range-chunk-size (constantly 10)
       #'config/reindexer-page-size (constantly 2)
       #'config/reindexer-index-batch-size (constantly 2)
       #'providers/get-provider get-provider
       #'es-health/get-health (fn [_system] (health))
       #'concept-scan/find-next-id (fn [_db provider start-id _dates]
                                     (swap! probed conj start-id)
                                     (first (ids-from provider start-id)))
       #'concept-scan/find-granules-in-window (fn [_db provider start-id end-id _dates]
                                                (map (granule-tables (:provider-id provider))
                                                     (take-while #(< % end-id) (ids-from provider start-id))))
       #'concept-indexer/with-fresh-caches (fn [system _concept-type] system)
       #'concept-indexer/index-concepts (fn [_system concept-type provider concept-ids]
                                          (index concept-ids)
                                          (swap! batches conj [concept-type (:provider-id provider) concept-ids])
                                          {:loaded (count concept-ids) :failed 0 :conflicts 0})}
      #(do
         (deref (job-runner/start-job system job) 10000 nil)
         {:job (jobs/get-job job-store (:job-id job))
          :probed @probed
          :batches @batches}))))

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

(deftest provider-scan-test
  (testing "indexes each window's granules once and probes only at the start and after empty windows"
    (let [system (create-system)
          {:keys [job probed batches]} (run-job system (create-provider-job system) {})]
      (is (= all-batches batches))
      (is (= [0 31 70 0 21] probed))
      (is (= {:status "completed" :total-dispatched 6 :providers-done #{"PROV1" "PROV2"}}
             (select-keys job [:status :total-dispatched :providers-done :scan-cursor :scan-provider])))
      (is (empty? @(:running-jobs system))))))

(deftest failure-test
  (let [fail-on (fn [concept-id failures]
                  (let [remaining (atom failures)]
                    (fn [concept-ids]
                      (when (and (some #{concept-id} concept-ids)
                                 (nat-int? (swap! remaining dec)))
                        (throw (Exception. "Elasticsearch is down"))))))]
    (testing "goes on from the last window after a failure, counting nothing twice"
      (let [system (create-system)
            {:keys [job batches]} (run-job system (create-provider-job system) {:index (fail-on "G3-PROV1" 2)})]
        (is (= (concat (repeat 3 (first all-batches)) (rest all-batches)) batches))
        (is (= ["completed" 6] ((juxt :status :total-dispatched) job)))
        (is (= "java.lang.Exception: Elasticsearch is down" (:last-error job)))))
    (testing "gives up only after failures in a row"
      (let [system (create-system)
            [fail-first fail-last] [(fail-on "G1-PROV1" 1) (fail-on "G5-PROV1" 1)]
            {:keys [job]} (run-job system (create-provider-job system)
                                   {:index (juxt fail-first fail-last) :max-failures 2})]
        (is (= ["completed" 6] ((juxt :status :total-dispatched) job)))))
    (testing "a job that failed for good can be resumed where it stopped"
      (let [{:keys [job-store] :as system} (create-system)
            {:keys [job]} (run-job system (create-provider-job system)
                                   {:index (fail-on "G4-PROV1" 1) :max-failures 1})]
        (is (= ["failed" 3 "PROV1" 11]
               ((juxt :status :total-dispatched :scan-provider :scan-cursor) job)))
        (let [{:keys [job batches]} (run-job system (jobs/resume-job job-store (:job-id job)) {})]
          (is (= (drop 2 all-batches) batches))
          (is (= ["completed" 6] ((juxt :status :total-dispatched) job))))))))

(deftest job-store-failure-test
  (testing "a job isn't marked as failed because the job store failed once while completing it"
    (let [system (create-system)
          job (create-provider-job system)
          finish-job jobs/finish-job
          attempted-statuses (atom [])]
      (with-redefs [jobs/finish-job (fn [store job status]
                                      (when (= 1 (count (swap! attempted-statuses conj status)))
                                        (throw (Exception. "The job store is down")))
                                      (finish-job store job status))]
        (is (= ["completed" 6]
               ((juxt :status :total-dispatched) (:job (run-job system job {})))))
        (is (= ["completed" "completed"] @attempted-statuses)))))
  (testing "a window whose cursor couldn't be saved isn't counted twice"
    (let [system (create-system)
          job (create-provider-job system)
          update-running-job jobs/update-running-job
          failures (atom 1)]
      (with-redefs [jobs/update-running-job (fn [store job changes]
                                              (when (and (= 11 (get-in changes [:set :scan-cursor]))
                                                         (nat-int? (swap! failures dec)))
                                                (throw (Exception. "The job store is down")))
                                              (update-running-job store job changes))]
        (is (= ["completed" 6]
               ((juxt :status :total-dispatched) (:job (run-job system job {})))))
        (is (neg? @failures))))))

(deftest pause-test
  (let [{:keys [job-store] :as system} (create-system)
        {:keys [job-id] :as job} (create-provider-job system)
        {:keys [job batches]} (run-job system job {:index (fn [concept-ids]
                                                            (when (some #{"G4-PROV1"} concept-ids)
                                                              (jobs/pause-job job-store job-id)))})]
    (testing "a paused job stops without saving the window it was in"
      (is (= (take 3 all-batches) batches))
      (is (= ["paused" 3 11] ((juxt :status :total-dispatched :scan-cursor) job))))
    (testing "resuming does that window again"
      (let [{:keys [job batches]} (run-job system (jobs/resume-job job-store job-id) {})]
        (is (= (drop 2 all-batches) batches))
        (is (= ["completed" 6] ((juxt :status :total-dispatched) job)))))))

(deftest stop-test
  (testing "a stopping task hands its job over to the next one"
    (let [{:keys [job-store] :as system} (create-system)
          {:keys [job batches]} (run-job system (create-provider-job system)
                                         {:index (fn [_] (deliver (:stop-signal system) true))})]
      (is (= 1 (count batches)))
      (is (= "running" (:status job)))
      (is (= [(:job-id job)] (map :job-id (jobs/find-lapsed-jobs job-store))))))
  (testing "even when the job is failing, rather than using up its retries"
    (let [{:keys [job-store] :as system} (create-system)
          {:keys [job]} (run-job system (create-provider-job system)
                                 {:get-provider (fn [& _]
                                                  (deliver (:stop-signal system) true)
                                                  (throw (Exception. "The database is down")))})]
      (is (= "running" (:status job)))
      (is (= [(:job-id job)] (map :job-id (jobs/find-lapsed-jobs job-store)))))))

(deftest take-over-test
  (testing "goes on with a lost job, even if another one can't be claimed"
    (let [{:keys [job-store] :as system} (create-system)
          claim-job jobs/claim-job
          claims (atom 0)
          started (atom [])]
      (doseq [provider-id ["PROV1" "PROV2"]]
        (jobs/hand-over-job job-store (jobs/create-job job-store {:concept-type "granules-by-provider"
                                                                  :providers-requested [provider-id]})))
      (with-redefs [job-runner/start-job (fn [_system job] (swap! started conj job))
                    jobs/claim-job (fn [store job]
                                     (when (= 1 (swap! claims inc))
                                       (throw (Exception. "The job store is down")))
                                     (claim-job store job))]
        (#'job-runner/take-over-lapsed-jobs system))
      (is (= 1 (count @started))))))

(deftest es-health-test
  (testing "indexes nothing while a cluster isn't green"
    (let [system (create-system)
          healths (atom (concat (repeat 3 (assoc green :granules "yellow")) (repeat green)))
          checks-left (atom 3)
          {:keys [job]} (run-job system (create-provider-job system)
                                 {:health #(do (swap! checks-left dec)
                                               (ffirst (swap-vals! healths rest)))
                                  :index (fn [_] (is (neg? @checks-left)))})]
      (is (= "completed" (:status job))))))

(deftest paged-scan-test
  (let [pages {nil ["TL1-PROV1" "TL2-PROV2"] "TL2-PROV2" ["TL3-PROV1"]}
        find-page (fn [cursor]
                    (when-let [concept-ids (pages cursor)]
                      {:concept-ids concept-ids :last-id (last concept-ids)}))]
    (testing "a concept type run splits its pages by provider"
      (with-redefs [concept-scan/find-concepts (fn [_db _provider concept-type cursor _page-size _before]
                                                 (is (= :tool concept-type))
                                                 (find-page cursor))]
        (let [{:keys [job-store] :as system} (create-system)
              {:keys [job batches]} (run-job system (jobs/create-job job-store {:concept-type "tools"}) {})]
          (is (= [[:tool "PROV1" ["TL1-PROV1"]] [:tool "PROV2" ["TL2-PROV2"]] [:tool "PROV1" ["TL3-PROV1"]]]
                 batches))
          (is (= ["completed" "TL3-PROV1"] ((juxt :status :scan-cursor) job))))))
    (testing "a generics run skips documents whose type is no longer approved"
      (with-redefs [concept-scan/find-concepts (fn [_db _provider _concept-type cursor & _]
                                                 (when-not cursor
                                                   {:concept-ids ["XX1-PROV1" "GRD1-PROV1"] :last-id "XX1-PROV1"}))]
        (let [{:keys [job-store] :as system} (create-system)
              {:keys [job batches]} (run-job system (jobs/create-job job-store {:concept-type "generics"}) {})]
          (is (= [[:grid "PROV1" ["GRD1-PROV1"]]] batches))
          (is (= "completed" (:status job))))))
    (testing "a collections run goes provider by provider, in smaller batches for large collections"
      (with-redefs [index-service/collection-large-file-provider-list (constantly ["PROV2"])
                    concept-scan/find-concepts (fn [_db {:keys [provider-id]} _concept-type cursor & _]
                                                 (when-not cursor
                                                   {:concept-ids (map #(str % "-" provider-id) ["C1" "C2"])
                                                    :last-id (str "C2-" provider-id)}))]
        (let [{:keys [job-store] :as system} (create-system)
              job (jobs/create-job job-store {:concept-type "collections"
                                              :providers-requested ["PROV1" "PROV2"]})]
          (is (= [[:collection "PROV1" ["C1-PROV1" "C2-PROV1"]]
                  [:collection "PROV2" ["C1-PROV2"]]
                  [:collection "PROV2" ["C2-PROV2"]]]
                 (:batches (run-job system job {})))))))
    (testing "a collection's granules run uses its provider's table"
      (with-redefs [concept-scan/find-collection-granules
                    (fn [_db {:keys [provider-id]} collection-id cursor & _]
                      (when-not cursor
                        (is (= ["PROV1" "C1-PROV1"] [provider-id collection-id]))
                        {:concept-ids ["G1-PROV1"] :last-id "G1-PROV1"}))]
        (let [{:keys [job-store] :as system} (create-system)
              job (jobs/create-job job-store {:concept-type "granules-by-collection"
                                              :collection-id "C1-PROV1"})]
          (is (= [[:granule "PROV1" ["G1-PROV1"]]] (:batches (run-job system job {})))))))))
