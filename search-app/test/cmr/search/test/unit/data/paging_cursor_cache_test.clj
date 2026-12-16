(ns cmr.search.test.unit.data.paging-cursor-cache-test
  "Tests that deep pages requested by offset start at the end of the previous page"
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.common.cache :as cache]
   [cmr.common.cache.in-memory-cache :as mem-cache]
   [cmr.common.services.search.query-model :as qm]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.search.es-index :as es-index]
   [cmr.elastic-utils.search.es-paging-cursor-cache :as paging-cursor-cache]
   [cmr.search.data.query-to-elastic]))

(def all-hits
  "The results of a search in order. Many of them have the same provider and start date."
  (for [i (range 100)]
    {:_id i :sort ["prov1" (quot i 7) i]}))

(defn- filtered-condition
  "Returns a condition for the granules in a collection with an access value up to the given maximum."
  [max-access-value]
  (qm/->ConditionGroup
   :and
   [(qm/string-condition :collection-concept-id "C1-PROV1" true false)
    (qm/numeric-range-condition :access-value 1 max-access-value)]))

(def failing-cache
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify cache/CmrCache
    (get-value [_ _] (throw (Exception. "Cache is down")))
    (set-value [_ _ _] (throw (Exception. "Cache is down")))))

(defn- create-context
  [cursor-cache]
  {:system {:caches {paging-cursor-cache/paging-cursor-cache-key cursor-cache}}})

(defn- search
  "Returns the ids of the results, the total and the request sent to Elasticsearch for a page. Offsets
  of 30 or more can use the cache."
  ([context query-params]
   (search context query-params {}))
  ([context query-params response-params]
   (let [requests (atom [])]
     (with-redefs [paging-cursor-cache/paging-cursor-min-offset (constantly 30)
                   es-index/context->conn (constantly nil)
                   es-index/concept-type->index-info
                   (constantly {:index-name "i" :type-name "granule"})
                   es-helper/search
                   (fn [_conn _index _type {:keys [size from search_after] :as request}]
                     (swap! requests conj request)
                     (merge {:hits {:total {:value (count all-hits)}
                                    :hits (->> all-hits
                                               (filter #(or (nil? search_after)
                                                            (pos? (compare (:sort %) search_after))))
                                               (drop from)
                                               (take size))}
                             :timed_out false}
                            response-params))]
       (let [response (es-index/send-query-to-elastic
                       context
                       (qm/query (merge {:concept-type :granule
                                         :result-format :xml
                                         :condition (filtered-condition 2)
                                         :page-size 10}
                                        query-params)))]
         (is (= 1 (count @requests)))
         {:ids (map :_id (get-in response [:hits :hits]))
          :total (get-in response [:hits :total :value])
          :from (:from (first @requests))
          :search-after (:search_after (first @requests))})))))

(deftest consecutive-pages-test
  (let [context (create-context (mem-cache/create-in-memory-cache))
        pages (mapv #(search context {:offset %}) (range 0 110 10))]
    (testing "pages are the same as when they are found by their offset"
      (is (= (concat (partition 10 (range 100)) [[]]) (map :ids pages)))
      (is (= #{100} (set (map :total pages)))))
    (testing "only deep pages start at the end of the previous page"
      (is (= [0 10 20 0 0 0 0 0 0 0 0] (map :from pages)))
      (is (= (concat [nil nil nil] (map #(:sort (nth all-hits %)) (range 29 100 10)))
             (map :search-after pages))))))

(deftest only-the-same-search-uses-a-cursor-test
  (let [context (create-context (mem-cache/create-in-memory-cache))
        _ (search context {:offset 30})
        uses-cursor? #(some? (:search-after (search context (merge {:offset 40} %))))]
    (is (uses-cursor? {}))
    (testing "the size of the next page can be different"
      (is (uses-cursor? {:page-size 5})))
    (testing "other pages"
      (is (not (uses-cursor? {:offset 41})))
      (is (not (uses-cursor? {:offset 60}))))
    (testing "a different condition, which is how ACLs are applied"
      (is (not (uses-cursor? {:condition (filtered-condition 3)}))))
    (testing "a different order"
      (is (not (uses-cursor? {:sort-keys [{:field :start-date :order :desc}]}))))))

(deftest incomplete-pages-are-not-saved-test
  (doseq [response-params [{:timed_out true} {:_shards {:total 5 :failed 1}}]]
    (let [context (create-context (mem-cache/create-in-memory-cache))]
      (search context {:offset 30} response-params)
      (is (nil? (:search-after (search context {:offset 40})))))))

(deftest unavailable-cache-test
  (doseq [context [{} (create-context failing-cache)]]
    (search context {:offset 30})
    (is (= {:ids (range 40 50) :total 100 :from 40 :search-after nil}
           (search context {:offset 40})))))

(deftest search-id-test
  (with-redefs [paging-cursor-cache/paging-cursor-min-offset (constantly 30)]
    (let [search-id #(paging-cursor-cache/search-id
                      (merge {:concept-type :granule :page-size 10 :offset 30} %1) "i" {} %2)
          by-date [{:start-date {:order :asc}}]]
      (is (string? (search-id {} by-date)))
      (is (string? (search-id {:offset 20} by-date)) "The next page is deep enough")
      (doseq [query [{:offset 10} {:page-size 0} {:page-size :unlimited} {:offset nil}
                     {:search-after ["a"]} {:scroll true} {:scroll-id "s"} {:concept-type :variable}]]
        (is (nil? (search-id query by-date)) (str query)))
      (is (nil? (search-id {} [{:_score {:order :desc}}])) "Scores can change"))))
