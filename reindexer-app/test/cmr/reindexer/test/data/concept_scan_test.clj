(ns cmr.reindexer.test.data.concept-scan-test
  "The queries themselves are covered by the system integration tests, which run them on Oracle."
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.oracle.sql-utils :as su]
   [cmr.reindexer.data.concept-scan :as concept-scan]))

(def ^:private provider
  {:provider-id "PROV1" :short-name "PROV1" :cmr-only false :small false})

(def ^:private date-range
  {:after "2026-12-01T00:00:00Z" :before "2026-12-02T00:00:00Z"})

(deftest find-next-id-test
  (let [probe-sql (fn [date-range]
                    (let [sql (atom nil)]
                      (with-redefs [su/query (fn [_db stmt]
                                               (reset! sql (first stmt))
                                               [{:id 42M}])]
                        (is (= 42 (concept-scan/find-next-id nil provider 7 date-range))))
                      @sql))]
    (testing "a dated probe can use the index on deleted and revision date"
      (is (re-find #"deleted IN \(0, 1\) AND REVISION_DATE >= .* AND REVISION_DATE <= "
                   (probe-sql date-range))))
    (testing "an undated probe ignores before and stays a primary key lookup"
      (is (not (re-find #"deleted|REVISION_DATE" (probe-sql (dissoc date-range :after))))))))

(deftest find-collection-granules-test
  (let [find-page (fn [& query-results]
                    (let [results (atom query-results)]
                      (with-redefs [su/query (fn [& _]
                                               (let [result (first @results)]
                                                 (swap! results rest)
                                                 result))]
                        (concept-scan/find-collection-granules
                         nil provider "C1-PROV1" "G1-PROV1" 2 date-range))))]
    (testing "a page without granules in the date range still moves the cursor"
      (is (= {:last-id "G9-PROV1" :concept-ids []}
             (find-page [{:concept_id "G5-PROV1"} {:concept_id "G9-PROV1"}] []))))
    (testing "there is no page after the last granule"
      (is (nil? (find-page []))))))
