(ns cmr.reindexer.test.services.concept-indexer-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common-app.services.kms-lookup :as kms-lookup]
   [cmr.common.hash-cache :as hash-cache]
   [cmr.elastic-utils.config :as es-config]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as index-set]
   [cmr.indexer.data.metrics-fetcher :as metrics-fetcher]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.redis-utils.redis :as redis]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.transmit.metadata-db :as metadata-db]))

(def ^:private tombstone
  {:concept-id "G2-PROV1"
   :revision-id 2
   :deleted true
   :provider-id "PROV1"
   :revision-date "2026-12-01T00:00:00.000Z"
   :extra-fields {:granule-ur "gran2" :parent-collection-id "C1-PROV1"}})

(defn- concept->doc
  [{:keys [concept-id]}]
  {:_id concept-id :_index "1_small_collections"})

(defn- doc-ids
  [{:keys [docs]}]
  (map :_id docs))

(defn- index-concepts
  "Indexes the concepts found in the database. Options:
  * :missing - ids of concepts that aren't in the database
  * :unconvertible, :fails-once - ids of concepts that can't be converted, ever or the first time
  * :expired - ids of concepts that have no document
  * :latest-revision-ids - map of concept id to its latest revision id after the conversion
  * :write-results - result of each write, a success by default
  * :get-latest-concept, :redis-up? - replace what is used to find out why conversions failed
  Returns the :results, the ids in each of the :conversions, and the :cluster and :docs of each of the
  :writes."
  [concept-type found {:keys [missing unconvertible fails-once expired latest-revision-ids
                              write-results get-latest-concept redis-up?]
                       :or {unconvertible #{}
                            get-latest-concept (constantly nil)
                            redis-up? true}}]
  (let [conversions (atom [])
        writes (atom [])]
    (with-redefs [concept-indexer/write-retry-waits [1 1]
                  concepts/get-latest-concepts (constantly found)
                  concepts/get-latest-concept-id-revision-id-tuples (constantly latest-revision-ids)
                  metadata-db/get-latest-concept get-latest-concept
                  redis/reachable? (constantly redis-up?)
                  index-set/get-concept-type-index-names (constantly nil)
                  acl-fetcher/get-acls (constantly nil)
                  index-service/prepare-batch
                  (fn [_context concepts {:keys [on-error]}]
                    (let [failing (if (empty? @conversions)
                                    (into unconvertible fails-once)
                                    unconvertible)]
                      (swap! conversions conj (map :concept-id concepts))
                      (run! on-error (filter (comp failing :concept-id) concepts))
                      (mapv concept->doc
                            (remove (comp (into failing expired) :concept-id) concepts))))
                  es/bulk-index-documents
                  (fn [_context docs cluster]
                    (let [result (nth write-results (count @writes) nil)]
                      (swap! writes conj {:cluster cluster :docs docs})
                      (merge {:failures [] :conflicts 0} result)))]
      (let [results (concept-indexer/index-concepts
                     {:stop-signal (promise)} concept-type {:provider-id "PROV1"}
                     (concat (map :concept-id found) missing))]
        {:results (select-keys results [:loaded :missing :expired :failed :conflicts])
         :conversions @conversions
         :writes @writes}))))

(deftest index-concepts-test
  (testing "counts each outcome, and writes a deleted-granules document for a tombstone"
    (is (= {:results {:loaded 4 :missing 1 :expired 1 :failed 2 :conflicts 1}
            :conversions [["G1-PROV1" "G2-PROV1" "G3-PROV1" "G4-PROV1"] ["G3-PROV1"]]
            :writes [{:cluster es-config/gran-elastic-name
                      :docs [{:_id "G1-PROV1" :_index "1_small_collections"}
                             {:_id "G2-PROV1" :_index "1_small_collections"}
                             {:_id "G2-PROV1"
                              :_index "1_deleted_granules_alias"
                              :version 2
                              :version_type "external_gte"
                              :concept-id "G2-PROV1"
                              :revision-date "2026-12-01T00:00:00.000Z"
                              :provider-id "PROV1"
                              :granule-ur "gran2"
                              :parent-collection-id "C1-PROV1"}]}]}
           (index-concepts :granule
                           [{:concept-id "G1-PROV1"} tombstone {:concept-id "G3-PROV1"} {:concept-id "G4-PROV1"}]
                           {:missing ["G5-PROV1"]
                            :unconvertible #{"G3-PROV1"}
                            :expired #{"G4-PROV1"}
                            :write-results [{:failures [{:_id "G1-PROV1" :status 400}] :conflicts 1}]}))))
  (testing "a batch whose concepts are all gone from the database"
    (let [{:keys [results conversions]} (index-concepts :granule [] {:missing ["G1-PROV1"]})]
      (is (= {:loaded 0 :missing 1 :expired 0 :failed 0 :conflicts 0} results))
      (is (empty? conversions)))))

(deftest superseded-concept-test
  (testing "a concept that changed or was deleted since it was loaded is left to normal indexing"
    (let [{:keys [results writes]} (index-concepts :collection
                                                   [{:concept-id "C1-PROV1" :revision-id 1}
                                                    {:concept-id "C2-PROV1" :revision-id 4}]
                                                   {:latest-revision-ids {"C1-PROV1" 2 "C2-PROV1" 4}})]
      (is (= [es-config/elastic-name] (map :cluster writes)))
      (is (= [["C2-PROV1"]] (map doc-ids writes)))
      (is (= {:loaded 2 :conflicts 1 :expired 0}
             (select-keys results [:loaded :conflicts :expired]))))))

(deftest retried-conversion-test
  (testing "a granule that couldn't be converted is converted again"
    (let [{:keys [results conversions writes]} (index-concepts
                                                :granule
                                                [{:concept-id "G1-PROV1"} {:concept-id "G2-PROV1"}]
                                                {:fails-once #{"G2-PROV1"}})]
      (is (= [["G1-PROV1" "G2-PROV1"] ["G2-PROV1"]] conversions))
      (is (= [["G1-PROV1" "G2-PROV1"]] (map doc-ids writes)))
      (is (= 0 (:failed results)))))
  (testing "all collections of the batch are converted again, because their KMS fields may be missing"
    (let [{:keys [conversions writes]} (index-concepts
                                        :collection
                                        [{:concept-id "C1-PROV1" :revision-id 1}
                                         {:concept-id "C2-PROV1" :revision-id 1}]
                                        {:fails-once #{"C2-PROV1"}
                                         :latest-revision-ids {"C1-PROV1" 1 "C2-PROV1" 1}})]
      (is (= (repeat 2 ["C1-PROV1" "C2-PROV1"]) conversions))
      (is (= [["C1-PROV1" "C2-PROV1"]] (map doc-ids writes))))))

(deftest keyword-lookup-test
  (testing "converting a batch reads each list of keywords once"
    (let [schemes-read (atom [])
          cache (reify hash-cache/CmrHashCache
                  (get-value [_ _cache-key scheme]
                    (swap! schemes-read conj scheme)
                    {}))]
      (with-redefs [index-service/prepare-batch
                    (fn [context concepts _options]
                      (doseq [_ concepts]
                        (kms-lookup/lookup-by-short-name context :platforms "Aqua")
                        (kms-lookup/lookup-by-umm-c-keyword
                         context :science-keywords {:Category "EARTH SCIENCE"})))]
        (#'concept-indexer/convert
         {:system {:caches {kms-lookup/kms-short-name-cache-key cache
                            kms-lookup/kms-umm-c-cache-key cache}}}
         [{:concept-id "C1-PROV1"} {:concept-id "C2-PROV1"}])
        (is (= [:platforms :science-keywords] @schemes-read))))))

(deftest usage-metrics-test
  (testing "the usage metrics are refreshed for collections"
    (let [indexer {:caches {}}
          refreshed (atom [])]
      (with-redefs [metrics-fetcher/refresh-cache #(swap! refreshed conj %)]
        (concept-indexer/with-fresh-caches {:embedded-systems {:indexer indexer}} :collection))
      (is (= [{:system indexer}] @refreshed)))))

(deftest temporary-failure-test
  (let [granules [{:concept-id "G1-PROV1"} {:concept-id "G3-PROV1"}]
        rejected {:failures [{:_id "G3-PROV1" :status 429}]}]
    (testing "only the documents Elasticsearch rejected are written again"
      (let [{:keys [results writes]} (index-concepts :granule granules {:write-results [rejected]})]
        (is (= 0 (:failed results)))
        (is (= [["G1-PROV1" "G3-PROV1"] ["G3-PROV1"]] (map doc-ids writes)))))
    (testing "throws after the last retry, so the job doesn't move past the documents"
      (is (thrown-with-msg? Exception #"Elasticsearch didn't accept 1 documents"
                            (index-concepts :granule granules {:write-results (repeat 3 rejected)}))))
    (testing "throws when conversions fail because Redis is down"
      (is (thrown-with-msg? Exception #"Redis is down"
                            (index-concepts :granule granules
                                            {:unconvertible #{"G1-PROV1"} :redis-up? false}))))
    (testing "throws when conversions fail because metadata-db is down"
      (is (thrown-with-msg? Exception #"metadata-db is down"
                            (index-concepts :granule granules
                                            {:unconvertible #{"G1-PROV1"}
                                             :get-latest-concept
                                             (fn [& _]
                                               (throw (Exception. "metadata-db is down")))}))))))
