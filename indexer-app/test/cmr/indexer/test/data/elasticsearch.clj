(ns cmr.indexer.test.data.elasticsearch
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.es-index-helper :as esi-helper]
   [cmr.elastic-utils.index-util :as esi]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as i]
   [cmr.indexer.data.index-set-elasticsearch :as index-set-es]
   [cmr.indexer.data.index-set-generics :as index-set-gen]
   [cmr.indexer.indexer-util :as indexer-util]
   [cmr.indexer.services.index-set-service :as index-set-svc]))

(def test-index-set
  "A real copy of an index set from UAT with the mappings replaced to be smaller and reduce churn"
  {:index-set
   (merge
    {:name "cmr-base-index-set",
     :id 1,
     :create-reason "indexer app requires this index set",
     :collection {:indexes [{:name "collections-v2",
                             :settings i/collection-setting-v2}
                            {:name "all-collection-revisions",
                             :settings i/collection-setting-v1}]
                  :mapping i/collection-mapping},
     :deleted-granule {:indexes [{:name "deleted_granules",
                                  :settings i/deleted-granule-setting}]
                       :mapping i/deleted-granule-mapping}
     :granule {:indexes
               [{:name "small_collections",
                 :settings i/granule-settings-for-small-collections-index}

                {:name "C274209-USGS_EROS",
                 :settings i/granule-settings-for-individual-indexes}
                {:name "C274211-USGS_EROS",
                 :settings i/granule-settings-for-individual-indexes}],
               :individual-index-settings i/granule-settings-for-individual-indexes
               :mapping i/granule-mapping}
     :tag {:indexes [{:name "tags",
                      :settings i/tag-setting}],
           :mapping i/tag-mapping},
     :variable {:indexes [{:name "variables",
                           :settings i/variable-setting}
                          {:name "all-variable-revisions",
                           :settings i/variable-setting}],
                :mapping i/variable-mapping},
     :service {:indexes [{:name "services",
                          :settings i/service-setting}
                         {:name "all-service-revisions",
                          :settings i/service-setting}],
               :mapping i/service-mapping},
     :tool {:indexes [{:name "tools",
                       :settings i/tool-setting}
                      {:name "all-tool-revisions",
                       :settings i/tool-setting}],
            :mapping i/tool-mapping},
     :subscription {:indexes [{:name "subscriptions",
                               :settings i/subscription-setting}
                              {:name "all-subscription-revisions",
                               :settings i/subscription-setting}],
                    :mapping i/subscription-mapping},
     :concepts {:collection {:collections "1_collections_v2",
                             :all-collection-revisions "1_all_collection_revisions"},
                :granule {:small_collections "1_small_collections",
                          :C274209-USGS_EROS "1_c274209_usgs_eros",
                          :C274211-USGS_EROS "1_c274211_usgs_eros"},
                :tag {:tags "1_tags"}
                :variable {:variables "1_variables"}}
     :autocomplete {:indexes [{:name "autocomplete"
                               :settings i/autocomplete-settings}]
                    :mapping i/autocomplete-mapping}}
    ;; merge into the set of indexes all the configured generic documents
    (index-set-gen/generic-mappings-generator))})

(deftest prepare-batch-on-error-test
  (testing "a concept that can't be converted is skipped and passed to on-error"
    (let [failed (atom [])
          concept {:concept-id "G1-PROV1" :revision-id 1}]
      (with-redefs [i/get-concept-index-names (fn [& _] (throw (Exception. "No index")))]
        (is (empty? (es/prepare-batch {} [concept] {:on-error #(swap! failed conj (:concept-id %))}))))
      (is (= ["G1-PROV1"] @failed)))))

(deftest bulk-index-documents-test
  (let [docs [{:_id "G1-PROV1" :_index "1_small_collections"}
              {:_id "G2-PROV1" :_index "1_small_collections"}
              {:_id "G3-PROV1" :_index "1_small_collections" :deleted true}]
        bulk-index (fn [response]
                     (with-redefs [indexer-util/context->conn (constantly nil)
                                   es-helper/bulk (constantly response)]
                       (es/bulk-index-documents {} docs "gran-elastic")))]
    (testing "returns the documents that failed, without missing deletes, and the number of conflicts"
      (is (= {:failures [{:_id "G1-PROV1" :status 400 :error "mapping"}] :conflicts 1}
             (bulk-index {:items [{:index {:_id "G1-PROV1" :status 400 :error "mapping"}}
                                  {:index {:_id "G2-PROV1" :status 409 :error "conflict"}}
                                  {:delete {:_id "G3-PROV1" :status 404}}]}))))
    (testing "returns indexed documents that weren't found, which means their index is missing"
      (is (= [{:_id "G1-PROV1" :status 404 :error "no such index"}]
             (:failures (bulk-index {:items [{:index {:_id "G1-PROV1" :status 404 :error "no such index"}}]})))))
    (testing "returns every document when the whole request fails"
      (is (= (for [id ["G1-PROV1" "G2-PROV1" "G3-PROV1"]]
               {:_id id :status 429 :error "rejected"})
             (:failures (bulk-index {:status 429 :error "rejected"})))))))

(deftest delete-granule-index-test
  (with-redefs [indexer-util/context->conn (constantly :connection)]
    (testing "when Elasticsearch successfully deletes the index, then delete-granule-index returns a status 200"
      (with-redefs [esi/delete-index (fn [connection index]
                                      (is (= :connection connection))
                                      (is (= "granule-index" index))
                                      {:acknowledged true})]
        (is (= {:acknowledged true :status 200}
               (es/delete-granule-index {} "granule-index")))))

    (testing "when Elasticsearch reports that the index is missing with status 404, then delete-granule-index returns a response with status 404"
      (with-redefs [esi/delete-index (fn [_connection _index]
                                      (throw (ex-info "Not found" {:status 404})))]
        (is (= {:status 404}
               (es/delete-granule-index {} "missing-granule-index")))))

    (testing "when Elasticsearch throws an exception without an HTTP status, then delete-granule-index returns a status 500"
      (with-redefs [esi/delete-index (fn [_connection _index]
                                      (throw (RuntimeException. "Connection failed")))]
        (is (= {:status 500}
               (es/delete-granule-index {} "granule-index")))))))

(deftest changed-index-names-test
  (with-redefs [esi-helper/written-index-names (constantly ["1_a"])
                esi-helper/metadata-versions (constantly {"1_a" {:aliases_version 2}
                                                          "1_b" {:aliases_version 3}
                                                          "1_c" {:aliases_version 2}})]
    (testing "written, changed and missing indexes are returned"
      (reset! @#'es/index-versions-after-reset
              {"elastic" {"1_a" {:aliases_version 2}
                          "1_b" {:aliases_version 2}
                          "1_c" {:aliases_version 2}}})
      (is (= ["1_a" "1_b" "1_d"]
             (#'es/changed-index-names :conn "elastic" ["1_a" "1_b" "1_c" "1_d"]))))
    (testing "without versions from an earlier reset only written and missing indexes are returned"
      (reset! @#'es/index-versions-after-reset {})
      (is (= ["1_a" "1_d"]
             (#'es/changed-index-names :conn "elastic" ["1_a" "1_b" "1_c" "1_d"]))))))

(deftest reset-es-store-test
  (let [default-index-sets (#'es/default-index-sets)
        calls (atom [])
        record (fn [call] (fn [& _] (swap! calls conj call) nil))]
    (with-redefs [index-set-es/get-index-set (fn [_ elastic-name _] (get default-index-sets elastic-name))
                  indexer-util/context->conn (constantly :conn)
                  indexer-util/context->es-store (constantly {:conn :conn})
                  esi-helper/written-index-names (constantly ["1_collections_v2"])
                  esi-helper/metadata-versions (fn [_ index-names] (zipmap index-names (repeat {})))
                  esi/create-index-alias (record :create-collections-alias)
                  index-set-es/delete-index (record :delete-default-index)
                  index-set-svc/delete-other-index-sets (record :delete-other-index-sets)
                  index-set-svc/save-index-set-to-mdb (record :save-index-set-to-mdb)
                  index-set-svc/index-requested-index-set (record :index-requested-index-set)
                  index-set-svc/reset (record :full-reset)
                  es/create-default-indexes (record :create-default-indexes)]
      (testing "only changed indexes are recreated, and the index set is saved after them"
        (with-redefs [index-set-svc/recreate-indices (fn [_ _ _ index-names]
                                                       (swap! calls conj [:recreate (vec index-names)]))]
          (reset! calls [])
          (es/reset-es-store {})
          (is (= [:delete-other-index-sets
                  [:recreate ["1_collections_v2"]]
                  :create-collections-alias
                  [:recreate []]
                  :save-index-set-to-mdb
                  :index-requested-index-set
                  :index-requested-index-set]
                 @calls))))
      (testing "a failure falls back to a full reset before anything is saved to metadata db"
        (with-redefs [index-set-svc/recreate-indices (fn [& _] (throw (ex-info "create failed" {})))]
          (reset! calls [])
          (es/reset-es-store {})
          (is (= [:delete-other-index-sets :full-reset :delete-default-index :create-default-indexes]
                 (dedupe @calls)))))
      (testing "an index set that is not the default one gets a full reset that deletes the default indexes left behind"
        (with-redefs [index-set-es/get-index-set (constantly nil)]
          (reset! calls [])
          (es/reset-es-store {})
          (is (= [:full-reset :delete-default-index :create-default-indexes]
                 (dedupe @calls))))))))

(deftest extra-granule-indexes-test
  (testing "extra indexes configured"
    (is (= ["C274209-USGS_EROS" "C274211-USGS_EROS"]
           (i/index-set->extra-granule-indexes test-index-set))))
  (testing "no extra indexes configured"
    (is (empty? (i/index-set->extra-granule-indexes (i/gran-base-index-set nil)))))
  (testing "Nil index set"
    ;; A nil index set is possible if there is no existing index set.
    (is (empty? (i/index-set->extra-granule-indexes nil)))))

(deftest requires-update-test
  (testing "No updates required"
    (is (not (es/index-set-requires-update? test-index-set test-index-set))))
  (testing "Updates required from individual index settings"
    (let [expected-index-set (update-in test-index-set [:index-set] dissoc :concepts)
          existing-gran-index-set (update-in test-index-set [:index-set :granule] dissoc :individual-index-settings)]
      (is (es/index-set-requires-update? existing-gran-index-set expected-index-set)))))

(deftest reconcile-resharded-index-test
  (let [initial-index-set
        {:index-set
         {:service
          {:indexes
           [{:name "services_2_shards"
             :settings {:index {:number_of_shards 2
                                :number_of_replicas 1}}}
            {:name "all-service-revisions"
             :settings {:index {:number_of_shards 5
                                :number_of_replicas 1}}}]}
          :collection
          {:indexes
           [{:name "collections-v2"
             :settings {:index {:number_of_shards 5
                                :number_of_replicas 1
                                :refresh_interval "1s"}}}
            {:name "all-collection-revisions"
             :settings {:index {:number_of_shards 5
                                :number_of_replicas 1}}}]}
          :granule
          {:indexes
           [{:name "small_collections"
             :settings {:index {:number_of_shards 5
                                :number_of_replicas 1
                                :max_result_window 1000000
                                :refresh_interval "1s"}}}
            {:name "C1200000009-PROV1"
             :settings {:index {:number_of_shards 5
                                :number_of_replicas 1
                                :max_result_window 1000000
                                :refresh_interval "1s"}}}]}}}

        ;; Case 1: same name exists — should NOT update anything
        resharded-already-exists
        [{:concept-type "service"
          :index-key "services"
          :index-name-without-id "services_2_shards"
          :num-shards 2}]

        ;; Case 2: new resharded version — should update canonical
        resharded-new
        [{:concept-type "collection"
          :index-key "collections-v2"
          :index-name-without-id "collections_v2_3_shards"
          :num-shards 3}]

        ;; Case 3: granule resharded version — should update canonical
        resharded-granule
        [{:concept-type "granule"
          :index-key "small_collections"
          :index-name-without-id "small_collections_50_shards"
          :num-shards 50}
         {:concept-type "granule"
          :index-key "C1200000009-PROV1"
          :index-name-without-id "c1200000009_prov1_10_shards"
          :num-shards 10}]]

    (testing "does nothing when the resharded index already exists"
      (let [result (es/reconcile-resharded-indexes
                    initial-index-set resharded-already-exists)
            updated-index (get-in result [:index-set :service :indexes 0])]
        (is (= "services_2_shards" (:name updated-index)))
        (is (= 2 (get-in updated-index [:settings :index :number_of_shards])))
        (is (= 1 (get-in updated-index [:settings :index :number_of_replicas])))))

    (testing "updates canonical index when resharded version not present, preserving other settings"
      (let [result (es/reconcile-resharded-indexes
                    initial-index-set resharded-new)
            updated-index (first (filter #(= "collections_v2_3_shards" (:name %))
                                         (get-in result [:index-set :collection :indexes])))]
        (is (= "collections_v2_3_shards" (:name updated-index)))
        (is (= 3 (get-in updated-index [:settings :index :number_of_shards]))
            "number_of_shards should be updated to the new shard count")
        (is (= 1 (get-in updated-index [:settings :index :number_of_replicas]))
            "number_of_replicas should be preserved")
        (is (= "1s" (get-in updated-index [:settings :index :refresh_interval]))
            "custom settings should be preserved")))

    (testing "updates granule canonical indexes when resharded versions provided, preserving other settings"
        (let [result (es/reconcile-resharded-indexes
                      initial-index-set resharded-granule)
              granule-indexes (get-in result [:index-set :granule :indexes])
              small-idx (first (filter #(= "small_collections_50_shards" (:name %)) granule-indexes))
              c120-idx  (first (filter #(= "c1200000009_prov1_10_shards" (:name %)) granule-indexes))]

          ;; Verify both were updated correctly
          (is (= "small_collections_50_shards" (:name small-idx)))
          (is (= 50 (get-in small-idx [:settings :index :number_of_shards]))
              "small_collections shard count should be updated to 50")
          (is (= "c1200000009_prov1_10_shards" (:name c120-idx)))
          (is (= 10 (get-in c120-idx [:settings :index :number_of_shards]))
              "C1200000009-PROV1 shard count should be updated to 10")

          ;; Common property checks
          (doseq [idx [small-idx c120-idx]]
            (is (= 1 (get-in idx [:settings :index :number_of_replicas]))
                "number_of_replicas should remain unchanged")
            (is (= "1s" (get-in idx [:settings :index :refresh_interval]))
                "refresh_interval should be preserved")
            (is (= 1000000 (get-in idx [:settings :index :max_result_window]))
                "max_result_window should be preserved"))))))
