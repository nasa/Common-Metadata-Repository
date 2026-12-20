(ns cmr.search.test.unit.data.single-collection-paging-test
  "Tests paging through all the granules in one collection"
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.common.services.search.query-model :as qm]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.search.es-group-query-conditions :as gc]
   [cmr.elastic-utils.search.es-index :as es-index]
   [cmr.search.data.query-to-elastic]))

(def collection-condition
  (qm/string-condition :collection-concept-id "C1-PROV1" true false))

(def access-value-condition
  (qm/numeric-range-condition :access-value 1 2))

(defn- granules
  "Returns the given number of granules. Some have the same start date and every nth is undated."
  [number undated-nth]
  (for [i (range number)]
    {:provider "prov1"
     :start-date (when-not (zero? (mod i undated-nth))
                   (mod (* 7 i) 23))
     :id i}))

(defn- sort-value
  "Returns the value that Elasticsearch sorts a granule by"
  [granule sort-key]
  (let [[field {:keys [missing]}] (first sort-key)]
    (case (name field)
      "provider-id-lowercase-doc-values" (:provider granule)
      "start-date-doc-values" (or (:start-date granule)
                                  (if (= "_first" missing) Long/MIN_VALUE Long/MAX_VALUE))
      "concept-seq-id-long" (:id granule))))

(defn- fake-search
  "Returns a replacement for es-helper/search that finds the given granules and records the requests"
  [all-granules requests]
  (fn [_conn _index _type {:keys [size from search_after track_total_hits] :as request}]
    (swap! requests conj request)
    (let [hits (->> all-granules
                    (map (fn [granule]
                           {:_id (:id granule)
                            :sort (mapv #(sort-value granule %) (:sort request))}))
                    (sort-by :sort)
                    (filter #(or (nil? search_after) (pos? (compare (:sort %) (vec search_after)))))
                    (drop (or from 0))
                    (take size))]
      {:hits (merge {:hits hits}
                    (when-not (false? track_total_hits)
                      {:total {:value (count all-granules) :relation "eq"}}))
       :timed_out false})))

(defn- search
  "Returns the response and the requests sent to Elasticsearch for a granule query"
  [all-granules query-params]
  (let [requests (atom [])]
    (with-redefs [es-helper/search (fake-search all-granules requests)
                  es-index/context->conn (constantly nil)
                  es-index/concept-type->index-info (constantly {:index-name "i" :type-name "granule"})]
      {:response (es-index/send-query-to-elastic
                  {}
                  (qm/query (merge {:concept-type :granule
                                    :result-format :xml
                                    :condition collection-condition
                                    :page-size 10}
                                   query-params)))
       :requests @requests})))

(defn- uses-original-sort?
  [{:keys [requests]}]
  (and (= 1 (count requests))
       (not (contains? (first requests) :track_total_hits))))

(defn- all-pages
  "Returns the hits of every page found by following search-after"
  [all-granules page-size]
  (loop [pages [] search-after nil]
    (let [{:keys [response]} (search all-granules {:page-size page-size :search-after search-after})
          hits (get-in response [:hits :hits])]
      (is (= (count all-granules) (get-in response [:hits :total :value])))
      (if (seq hits)
        (recur (conj pages hits) (:sort (last hits)))
        pages))))

(deftest every-page-is-the-same-as-the-original-sort-test
  (doseq [[number undated-nth] [[100 10] [100 2] [100 1] [100 1000] [7 3] [0 1]]
          page-size [1 10 33 100 150]
          :let [all-granules (granules number undated-nth)
                expected (->> all-granules
                              (map (fn [{:keys [provider start-date id]}]
                                     {:_id id :sort [provider (or start-date Long/MAX_VALUE) id]}))
                              (sort-by :sort))]]
    (is (= (partition-all page-size expected)
           (map (partial map #(select-keys % [:_id :sort])) (all-pages all-granules page-size)))
        (str [number undated-nth page-size]))))

(deftest requests-test
  (let [all-granules (granules 100 10)
        order-of-missing #(map (fn [request] (-> request :sort first vals first :missing)) %)
        page-requests #(filter (comp pos? :size) (:requests %))]
    (testing "the first page and count are separate"
      (let [{:keys [requests] :as result} (search all-granules {})]
        (is (= [0 10] (sort (map :size requests))))
        (is (= [false] (map :track_total_hits (page-requests result))))
        (is (= [2] (map (comp count :sort) (page-requests result))))))
    (testing "undated granules are first after a cursor"
      (is (= ["_first"]
             (order-of-missing (page-requests (search all-granules {:search-after ["prov1" 3 50]}))))))
    (testing "a short page is repeated with undated granules last"
      (is (= ["_first" nil]
             (order-of-missing (page-requests (search all-granules {:search-after ["prov1" 22 80]}))))))
    (testing "undated granules are last after an undated granule"
      (is (= [nil]
             (order-of-missing
              (page-requests (search all-granules {:search-after ["prov1" Long/MAX_VALUE 0]}))))))))

(deftest only-unfiltered-collections-in-default-order-test
  (let [all-granules (granules 20 10)
        other-collection (qm/string-condition :collection-concept-id "C2-PROV1" true false)]
    (testing "conditions that match a whole collection"
      (doseq [condition [collection-condition
                         (qm/->ConditionGroup :and [collection-condition collection-condition])
                         (qm/->ConditionGroup :and [collection-condition qm/match-all])
                         (qm/->ConditionGroup
                          :and
                          [collection-condition
                           (qm/->ConditionGroup
                            :or
                            [collection-condition
                             (qm/->ConditionGroup
                              :and [collection-condition access-value-condition])])])]]
        (is (not (uses-original-sort? (search all-granules {:condition condition}))))))
    (testing "conditions that do not match exactly one collection"
      (doseq [condition [qm/match-all
                         access-value-condition
                         (qm/->NegatedCondition other-collection)
                         (gc/and-conds [collection-condition access-value-condition])
                         (gc/or-conds [collection-condition access-value-condition])
                         (qm/->ConditionGroup :or [collection-condition other-collection])
                         (qm/string-conditions :collection-concept-id ["C1-PROV1" "C2-PROV1"] true)]]
        (is (uses-original-sort? (search all-granules {:condition condition})))))
    (testing "other queries"
      (doseq [params [{:sort-keys [{:field :start-date :order :asc}]}
                      {:sort-keys [{:field :provider-id :order :desc} {:field :start-date :order :asc}]}
                      {:aggregations {:a {:terms {:field :b}}}}
                      {:scroll true}
                      {:search-after ["prov2" 3 50]}]]
        (is (uses-original-sort? (search all-granules params)) (str params))))
    (testing "the default order given as a parameter"
      (is (not (uses-original-sort?
                (search all-granules {:sort-keys [{:field :provider :order :asc}
                                                  {:field :start-date :order :asc}]})))))))
