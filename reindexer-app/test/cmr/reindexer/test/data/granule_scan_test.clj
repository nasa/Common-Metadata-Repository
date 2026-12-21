(ns cmr.reindexer.test.data.granule-scan-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [cmr.oracle.sql-utils :as su]
   [cmr.reindexer.data.granule-scan :as granule-scan]))

(def ^:private provider
  {:provider-id "PROV1" :short-name "PROV1" :cmr-only false :small false})

(def ^:private date-range
  {:after "2026-12-01T00:00:00Z" :before "2026-12-02T00:00:00Z"})

(def ^:private date-conditions
  (str "AND REVISION_DATE >= TO_TIMESTAMP_TZ('2026-12-01T00:00:00 +00:00', 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM') "
       "AND REVISION_DATE <= TO_TIMESTAMP_TZ('2026-12-02T00:00:00 +00:00', 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM')"))

(defn- run-query
  "Calls f with su/query returning rows. Returns f's result and the statement it ran."
  [rows f]
  (let [statement (atom nil)
        result (with-redefs [su/query (fn [_db stmt] (reset! statement stmt) rows)]
                 (f))]
    [result (update @statement 0 string/trim)]))

(deftest find-next-id-test
  (testing "a dated probe"
    (is (= [42 [(str "SELECT MIN(id) AS id FROM METADATA_DB.prov1_granules WHERE id >= ? " date-conditions) 7]]
           (run-query [{:id 42M}] #(granule-scan/find-next-id nil provider 7 date-range)))))
  (testing "an undated probe ignores before, so it stays a primary key lookup"
    (is (= [nil ["SELECT MIN(id) AS id FROM METADATA_DB.prov1_granules WHERE id >= ?" 0]]
           (run-query [{:id nil}] #(granule-scan/find-next-id nil provider 0 (dissoc date-range :after)))))))

(deftest find-revisions-test
  (is (= [[["G1-PROV1" 3]]
          [(str "SELECT concept_id, revision_id FROM METADATA_DB.prov1_granules WHERE id >= ? AND id < ? "
                date-conditions)
           1 20001]]
         (run-query [{:concept_id "G1-PROV1" :revision_id 3M}]
                    #(granule-scan/find-revisions nil provider 1 20001 date-range)))))
