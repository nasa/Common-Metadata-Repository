(ns cmr.reindexer.test.data.concept-scan-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [cmr.oracle.sql-utils :as su]
   [cmr.reindexer.data.concept-scan :as concept-scan]))

(def ^:private provider
  {:provider-id "PROV1" :short-name "PROV1" :cmr-only false :small false})

(def ^:private date-range
  {:after "2026-12-01T00:00:00Z" :before "2026-12-02T00:00:00Z"})

(def ^:private date-conditions
  (str "AND REVISION_DATE >= TO_TIMESTAMP_TZ('2026-12-01T00:00:00 +00:00', 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM') "
       "AND REVISION_DATE <= TO_TIMESTAMP_TZ('2026-12-02T00:00:00 +00:00', 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM')"))

(defn- run-queries
  "Calls f with each query returning the next of the results. Returns f's result and the statements,
  with single spaces."
  [results f]
  (let [statements (atom [])
        results (atom results)
        result (with-redefs [su/query (fn [_db stmt]
                                        (swap! statements conj
                                               (update (vec stmt) 0 #(string/trim (string/replace % #" +" " "))))
                                        (ffirst (swap-vals! results rest)))]
                 (f))]
    [result @statements]))

(defn- concept-rows
  [& concept-ids]
  (for [concept-id concept-ids]
    {:concept_id concept-id}))

(deftest find-next-id-test
  (testing "a dated probe"
    (is (= [42 [[(str "SELECT MIN(id) AS id FROM METADATA_DB.prov1_granules WHERE id >= ? " date-conditions) 7]]]
           (run-queries [[{:id 42M}]] #(concept-scan/find-next-id nil provider 7 date-range)))))
  (testing "an undated probe ignores before, so it stays a primary key lookup"
    (is (= [nil [["SELECT MIN(id) AS id FROM METADATA_DB.prov1_granules WHERE id >= ?" 0]]]
           (run-queries [[{:id nil}]]
                        #(concept-scan/find-next-id nil provider 0 (dissoc date-range :after)))))))

(deftest find-granules-in-window-test
  (is (= [["G1-PROV1"]
          [[(str "SELECT concept_id, revision_id FROM METADATA_DB.prov1_granules WHERE id >= ? AND id < ? "
                 date-conditions)
            1 20001]]]
         (run-queries [(concept-rows "G1-PROV1")]
                      #(concept-scan/find-granules-in-window nil provider 1 20001 date-range)))))

(deftest find-collection-granules-test
  (testing "the page ends at the last granule of the first query, even if none are in the date range"
    (is (= [{:last-id "G9-PROV1" :concept-ids []}
            [["SELECT concept_id FROM METADATA_DB.prov1_granules WHERE parent_collection_id = 'C1-PROV1' AND concept_id > ? ORDER BY concept_id, revision_id FETCH FIRST 2 ROWS ONLY"
              "G1-PROV1"]
             [(str "SELECT concept_id, MAX(revision_id) AS revision_id, MAX(deleted) KEEP (DENSE_RANK LAST ORDER BY revision_id) AS deleted FROM METADATA_DB.prov1_granules WHERE parent_collection_id = 'C1-PROV1' AND deleted IN (0, 1) AND concept_id <= ? AND concept_id > ? "
                   date-conditions
                   " GROUP BY concept_id ORDER BY concept_id")
              "G9-PROV1" "G1-PROV1"]]]
           (run-queries [(concept-rows "G5-PROV1" "G9-PROV1") []]
                        #(concept-scan/find-collection-granules
                          nil provider "C1-PROV1" "G1-PROV1" 2 date-range)))))
  (testing "there is no page after the last granule"
    (is (nil? (first (run-queries [[]] #(concept-scan/find-collection-granules
                                         nil provider "C1-PROV1" nil 2 date-range)))))))

(deftest find-concepts-test
  (let [before-condition "REVISION_DATE <= TO_TIMESTAMP_TZ(?, 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM')"
        aggregate #(str "SELECT concept_id, MAX(revision_id) AS revision_id FROM METADATA_DB." %
                        " GROUP BY concept_id HAVING MAX(deleted) KEEP (DENSE_RANK LAST ORDER BY revision_id) = 0 ORDER BY concept_id")]
    (testing "a generic type is found by its concept id prefix"
      (is (= [{:last-id "GRD2-PROV1" :concept-ids ["GRD2-PROV1"]}
              [["SELECT DISTINCT concept_id FROM METADATA_DB.cmr_generic_documents WHERE concept_id > ? AND concept_id LIKE ? ORDER BY concept_id FETCH FIRST 2 ROWS ONLY"
                "GRD1-PROV1" "GRD%"]
               [(aggregate (str "cmr_generic_documents WHERE concept_id > ? AND concept_id LIKE ? AND concept_id <= ? AND "
                                before-condition))
                "GRD1-PROV1" "GRD%" "GRD2-PROV1" "2026-12-02T00:00:00 +00:00"]]]
             (run-queries [(concept-rows "GRD2-PROV1") (concept-rows "GRD2-PROV1")]
                          #(concept-scan/find-concepts
                            nil nil :grid "GRD1-PROV1" 2 (:before date-range))))))
    (testing "a small provider's collections are picked out of the shared table"
      (is (= ["SELECT DISTINCT concept_id FROM METADATA_DB.small_prov_collections WHERE provider_id = ? ORDER BY concept_id FETCH FIRST 2 ROWS ONLY"
              "PROV1"]
             (-> (run-queries [[]] #(concept-scan/find-concepts
                                     nil (assoc provider :small true) :collection nil 2 (:before date-range)))
                 second
                 first))))))
