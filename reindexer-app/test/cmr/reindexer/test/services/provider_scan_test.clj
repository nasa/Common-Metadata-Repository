(ns cmr.reindexer.test.services.provider-scan-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.granule-scan :as granule-scan]
   [cmr.reindexer.services.granule-indexer :as granule-indexer]
   [cmr.reindexer.services.provider-scan :as provider-scan]))

(defn- run-scan
  "Reindexes a provider whose table holds the given map of id to [concept-id revision-id], in
  windows of 10 ids and batches of 2. Returns the totals, the ids probed from, and the batches."
  [table params]
  (let [probes (atom [])
        batches (atom [])]
    (with-redefs [config/reindexer-id-range-chunk-size (constantly 10)
                  config/reindexer-index-batch-size (constantly 2)
                  granule-scan/find-next-id (fn [_db _provider min-id _date-range]
                                              (swap! probes conj min-id)
                                              (first (sort (filter #(>= % min-id) (keys table)))))
                  granule-scan/find-revisions (fn [_db _provider start-id end-id _date-range]
                                                (vals (filter #(<= start-id (key %) (dec end-id)) table)))
                  granule-indexer/clear-parent-collections (constantly nil)
                  granule-indexer/index-granules (fn [_system _provider concept-ids]
                                                   (swap! batches conj (set concept-ids))
                                                   {:loaded (count concept-ids) :failed 0})]
      (let [totals (provider-scan/reindex-provider {} "request" {:provider-id "PROV1"} params)]
        {:totals (select-keys totals [:revisions :loaded :failed])
         :probes @probes
         :batches @batches}))))

(deftest reindex-provider-test
  (let [table {1 ["G1-PROV1" 1]
               2 ["G2-PROV1" 1]
               3 ["G1-PROV1" 2]
               4 ["G3-PROV1" 1]
               ;; Past a gap wider than a window
               50 ["G4-PROV1" 1]}]
    (testing "indexes each window's granules once and probes only at the start and after empty windows"
      (let [{:keys [totals probes batches]} (run-scan table {})]
        (is (= {:revisions 5 :loaded 4 :failed 0} totals))
        (is (= [0 21 70] probes))
        (is (= #{"G1-PROV1" "G2-PROV1" "G3-PROV1" "G4-PROV1"} (reduce into batches)))
        (is (every? #(<= (count %) 2) batches))))
    (testing "stops after max-windows"
      (is (= {:revisions 4 :loaded 3 :failed 0} (:totals (run-scan table {:max-windows 1})))))))
