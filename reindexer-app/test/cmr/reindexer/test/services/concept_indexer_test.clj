(ns cmr.reindexer.test.services.concept-indexer-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common-app.services.kms-lookup :as kms-lookup]
   [cmr.common.hash-cache :as hash-cache]
   [cmr.elastic-utils.config :as es-config]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as index-set]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.redis-utils.redis :as redis]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.transmit.metadata-db :as metadata-db]))

(def ^:private granule
  {:concept-id "G1-PROV1" :revision-id 1})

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

(defn- index-concepts
  "Indexes the concepts, granules unless another type is given. unconvertible? tells which can't be
  converted, and expired? which have no document. Each write returns the next of the write results, or
  success. Returns the :results, the ids in each of the :conversions, and the :writes, as the cluster
  and the documents."
  [loaded {:keys [concept-type unconvertible? expired? write-results get-latest-concept redis-up?
                  latest-revision-ids]
           :or {concept-type :granule
                unconvertible? (constantly false)
                expired? (constantly false)
                redis-up? true
                get-latest-concept (constantly nil)}}]
  (let [conversions (atom [])
        writes (atom [])
        write-results (atom write-results)]
    (with-redefs-fn
      {#'concept-indexer/write-retry-waits [1 1]
       #'concepts/get-latest-concepts (constantly loaded)
       #'concepts/get-latest-concept-id-revision-id-tuples (constantly latest-revision-ids)
       #'metadata-db/get-latest-concept get-latest-concept
       #'redis/reachable? (constantly redis-up?)
       #'index-set/get-concept-type-index-names (constantly nil)
       #'acl-fetcher/get-acls (constantly nil)
       #'index-service/prepare-batch (fn [_context concepts {:keys [on-error]}]
                                       (swap! conversions conj (map :concept-id concepts))
                                       (let [unconverted (set (filter unconvertible? concepts))]
                                         (run! on-error unconverted)
                                         (map concept->doc (remove (some-fn unconverted expired?) concepts))))
       #'es/bulk-index-documents (fn [_context docs cluster]
                                   (swap! writes conj [cluster docs])
                                   (merge {:failures [] :conflicts 0}
                                          (ffirst (swap-vals! write-results rest))))}
      #(let [results (concept-indexer/index-concepts
                      {:stop-signal (promise)} concept-type {:provider-id "PROV1"}
                      ["G1-PROV1" "G2-PROV1" "G3-PROV1" "G4-PROV1" "G5-PROV1"])]
         {:results (select-keys results [:loaded :missing :expired :failed :conflicts])
          :conversions @conversions
          :writes @writes}))))

(deftest index-concepts-test
  (testing "counts each outcome, and writes a deleted-granules document for a tombstone"
    (is (= {:results {:loaded 4 :missing 1 :expired 1 :failed 2 :conflicts 1}
            :conversions [["G1-PROV1" "G2-PROV1" "G3-PROV1" "G4-PROV1"] ["G3-PROV1"]]
            :writes [[es-config/gran-elastic-name
                      [(concept->doc granule)
                       (concept->doc tombstone)
                       {:_id "G2-PROV1"
                        :_index "1_deleted_granules_alias"
                        :version 2
                        :version_type "external_gte"
                        :concept-id "G2-PROV1"
                        :revision-date "2026-12-01T00:00:00.000Z"
                        :provider-id "PROV1"
                        :granule-ur "gran2"
                        :parent-collection-id "C1-PROV1"}]]]}
           (index-concepts [granule tombstone {:concept-id "G3-PROV1"} {:concept-id "G4-PROV1"}]
                           {:unconvertible? (comp #{"G3-PROV1"} :concept-id)
                            :expired? (comp #{"G4-PROV1"} :concept-id)
                            :write-results [{:failures [{:_id "G1-PROV1" :status 400}] :conflicts 1}]})))))

(deftest superseded-concept-test
  (testing "a concept that changed or was deleted since it was loaded is left to normal indexing"
    (let [{:keys [results writes]} (index-concepts [{:concept-id "C1-PROV1" :revision-id 1}
                                                    {:concept-id "C2-PROV1" :revision-id 4}]
                                                   {:concept-type :collection
                                                    :latest-revision-ids {"C1-PROV1" 2 "C2-PROV1" 4}})]
      (is (= [["C2-PROV1"]] (map #(map :_id (second %)) writes)))
      (is (= [2 1 0] ((juxt :loaded :conflicts :expired) results))))))

(deftest retried-conversion-test
  (let [fails-once #(let [failures (atom 1)]
                      (fn [{:keys [concept-id]}]
                        (and (= "2" (subs concept-id 1 2)) (nat-int? (swap! failures dec)))))
        converted (fn [concept-type ids]
                    (let [concepts (map #(hash-map :concept-id % :revision-id 1) ids)
                          {:keys [results conversions writes]} (index-concepts
                                                    concepts
                                                    {:concept-type concept-type
                                                     :unconvertible? (fails-once)
                                                     :latest-revision-ids (zipmap ids (repeat 1))})]
                      [(:failed results) (last conversions) (map :_id (second (first writes)))]))]
    (testing "only the concept that couldn't be converted is converted again"
      (is (= [0 ["G2-PROV1"] ["G1-PROV1" "G2-PROV1"]]
             (converted :granule ["G1-PROV1" "G2-PROV1"]))))
    (testing "all collections are, because the others may lack their KMS fields"
      (is (= [0 ["C1-PROV1" "C2-PROV1"] ["C1-PROV1" "C2-PROV1"]]
             (converted :collection ["C1-PROV1" "C2-PROV1"]))))))

(deftest keyword-lookup-test
  (testing "converting a batch reads each list of keywords once, not for each keyword"
    (let [schemes-read (atom [])
          cache (reify hash-cache/CmrHashCache
                  (get-value [_ _cache-key scheme]
                    (swap! schemes-read conj scheme)
                    {"aqua" {:short-name "AQUA"} "terra" {:short-name "TERRA"}}))]
      (with-redefs [index-service/prepare-batch
                    (fn [context short-names _options]
                      (dotimes [_ 2]
                        (kms-lookup/lookup-by-umm-c-keyword
                         context :science-keywords {:Category "EARTH SCIENCE"}))
                      (mapv #(kms-lookup/lookup-by-short-name context :platforms %) short-names))]
        (is (= [[{:short-name "AQUA"} {:short-name "TERRA"}] []]
               (#'concept-indexer/convert
                {:system {:caches {kms-lookup/kms-short-name-cache-key cache
                                   kms-lookup/kms-umm-c-cache-key cache}}}
                ["AQUA" "TERRA"])))
        (is (= [:science-keywords :platforms] @schemes-read))))))

(deftest temporary-failure-test
  (let [granules [granule {:concept-id "G3-PROV1"}]
        rejected {:failures [{:_id "G3-PROV1" :status 429}]}]
    (testing "only the documents Elasticsearch rejected are written again"
      (let [{:keys [results writes]} (index-concepts granules {:write-results [rejected]})]
        (is (= 0 (:failed results)))
        (is (= [["G1-PROV1" "G3-PROV1"] ["G3-PROV1"]] (map #(map :_id (second %)) writes)))))
    (testing "throws after the last retry, so the job doesn't move past them"
      (is (thrown-with-msg? Exception #"Elasticsearch didn't accept 1 documents"
                            (index-concepts granules {:write-results (repeat 3 rejected)}))))
    (testing "throws when metadata-db or Redis is down, which also makes conversions fail"
      (is (thrown-with-msg? Exception #"Redis is down"
                            (index-concepts granules {:unconvertible? (constantly true) :redis-up? false})))
      (is (thrown-with-msg? Exception #"metadata-db is down"
                            (index-concepts granules
                                            {:unconvertible? (constantly true)
                                             :get-latest-concept (fn [& _]
                                                                   (throw (Exception. "metadata-db is down")))}))))))
