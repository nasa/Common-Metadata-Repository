(ns cmr.reindexer.test.services.granule-indexer-test
  (:require
   [clojure.test :refer [deftest is]]
   [cmr.elastic-utils.config :as es-config]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.reindexer.services.granule-indexer :as granule-indexer]))

(deftest index-granules-test
  (let [granule {:concept-id "G1-PROV1" :revision-id 1}
        tombstone {:concept-id "G2-PROV1"
                   :revision-id 2
                   :deleted true
                   :provider-id "PROV1"
                   :revision-date "2026-12-01T00:00:00.000Z"
                   :extra-fields {:granule-ur "gran2" :parent-collection-id "C1-PROV1"}}
        unconvertible {:concept-id "G3-PROV1" :revision-id 1}
        expired {:concept-id "G4-PROV1" :revision-id 1}
        docs [{:_id "G1-PROV1" :_index "1_small_collections"}
              {:_id "G2-PROV1" :_index "1_small_collections" :deleted true}]
        written (atom nil)
        results (with-redefs [concepts/get-latest-concepts (constantly [granule tombstone unconvertible expired])
                              index-service/prepare-batch (fn [_context _batch {:keys [on-error]}]
                                                            (on-error unconvertible)
                                                            docs)
                              es/bulk-index-documents (fn [_context docs cluster]
                                                        (reset! written [cluster docs])
                                                        [{:_id "G1-PROV1" :status 429}])]
                  (granule-indexer/index-granules
                   {} {:provider-id "PROV1"} ["G1-PROV1" "G2-PROV1" "G3-PROV1" "G4-PROV1" "G5-PROV1"]))]
    (is (= {:loaded 4 :missing 1 :expired 1 :failed 2}
           (select-keys results [:loaded :missing :expired :failed])))
    (is (= [es-config/gran-elastic-name
            [(first docs)
             (second docs)
             {:_id "G2-PROV1"
              :_index "1_deleted_granules_alias"
              :version 2
              :version_type "external_gte"
              :concept-id "G2-PROV1"
              :revision-date "2026-12-01T00:00:00.000Z"
              :provider-id "PROV1"
              :granule-ur "gran2"
              :parent-collection-id "C1-PROV1"}]]
           @written))))
