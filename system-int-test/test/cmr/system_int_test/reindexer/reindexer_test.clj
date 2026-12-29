(ns cmr.system-int-test.reindexer.reindexer-test
  "Integration tests for the reindexer app."
  (:require
   [cheshire.core :as json]
   [clj-http.client :as client]
   [clj-time.core :as t]
   [clj-time.format :as f]
   [clojure.test :refer [deftest is use-fixtures]]
   [cmr.common.util :refer [are3]]
   [cmr.mock-echo.client.echo-util :as echo-util]
   [cmr.system-int-test.bootstrap.bulk-index.core :as core]
   [cmr.system-int-test.data2.collection :as data2-collection]
   [cmr.system-int-test.data2.core :as data2-core]
   [cmr.system-int-test.search.misc.generic-association-test :as association-test]
   [cmr.system-int-test.system :as system]
   [cmr.system-int-test.utils.association-util :as association-util]
   [cmr.system-int-test.utils.generic-util :as generic]
   [cmr.system-int-test.utils.index-util :as index]
   [cmr.system-int-test.utils.ingest-util :as ingest]
   [cmr.system-int-test.utils.search-util :as search]
   [cmr.system-int-test.utils.url-helper :as url]
   [cmr.transmit.config :as transmit-config]))

(use-fixtures :each (ingest/reset-fixture [{:provider-guid "provguid1" :provider-id "PROV1"}
                                           {:provider-guid "provguid2" :provider-id "SMALL" :small true}]
                                          {:grant-all-ingest? true
                                           :grant-all-search? true
                                           :grant-all-access-control? false}))

(def ^:private job-timeout-ms 60000)

(defn- reindexer-request
  [method path]
  (:body (client/request {:method method
                          :url (url/reindexer-url path)
                          :headers {transmit-config/token-header (transmit-config/echo-system-token)}
                          :as :json
                          :connection-manager (system/conn-mgr)})))

(defn- reindex
  "Starts a run and waits until its job has ended. Returns the job's status and number of failures."
  [path]
  (let [job-path (str "jobs/" (:request_id (reindexer-request :post (str "reindex/" path))))
        deadline (+ (System/currentTimeMillis) job-timeout-ms)]
    (loop []
      (let [job (reindexer-request :get job-path)]
        (if (and (= "running" (:status job)) (< (System/currentTimeMillis) deadline))
          (do
            (Thread/sleep 200)
            (recur))
          (do
            (index/wait-until-indexed)
            (select-keys job [:status :total_failed])))))))

(defn- time-string
  "Returns the current time minus the period."
  [period]
  (f/unparse (f/formatters :date-time-no-ms) (t/minus (t/now) period)))

(defn- find-granules
  "Returns the ids of the provider's indexed granules."
  []
  (set (map :id (:refs (search/find-refs :granule {:provider "PROV1"})))))

(defn- find-deleted-granules
  "Returns the ids of the granules that the deleted granules search finds."
  []
  (let [{:keys [body]} (search/find-deleted-granules {:revision_date (time-string (t/days 1))})]
    (set (map :concept-id (json/parse-string body true)))))

(deftest ^:oracle reindex-granules
  (system/only-with-real-database
   (let [collection (core/save-collection "PROV1" 1)
         after (str "?after=" (time-string (t/days 1)))
         ;; Within the date range of the runs with an after date
         attributes {:revision-date (time-string (t/hours 1))}]
     (are3 [n path]
       (let [deleted (core/save-granule "PROV1" n collection attributes)
             _ (index/wait-until-indexed)
             indexed-before (find-granules)
             _ (core/disable-automatic-indexing)
             missing (core/save-granule "PROV1" (inc n) collection attributes)
             _ (core/delete-concept deleted)
             _ (core/reenable-automatic-indexing)]
         (is (contains? indexed-before (:concept-id deleted)))
         (is (= {:status "completed" :total_failed 0} (reindex path)))
         (is (= (-> indexed-before
                    (disj (:concept-id deleted))
                    (conj (:concept-id missing)))
                (find-granules)))
         (is (contains? (find-deleted-granules) (:concept-id deleted))))

       "a provider"
       1 "granules/provider/PROV1"

       "a provider, after a date"
       3 (str "granules/provider/PROV1" after)

       "a collection"
       5 (str "granules/collection/" (:concept-id collection))

       "a collection, after a date"
       7 (str "granules/collection/" (:concept-id collection) after)))))

(deftest ^:oracle reindex-granules-in-date-range
  (system/only-with-real-database
   (let [collection (core/save-collection "PROV1" 1)
         save-granule (fn [n age]
                        (core/save-granule "PROV1" n collection {:revision-date (time-string age)}))
         _ (index/wait-until-indexed)
         _ (core/disable-automatic-indexing)
         _ (save-granule 1 (t/days 2))
         in-range (save-granule 2 (t/hours 12))
         _ (save-granule 3 (t/hours 1))
         _ (core/reenable-automatic-indexing)
         date-range (format "?after=%s&before=%s" (time-string (t/days 1)) (time-string (t/hours 6)))]
     (doseq [path ["granules/provider/PROV1"
                   (str "granules/collection/" (:concept-id collection))]]
       (is (= {:status "completed" :total_failed 0} (reindex (str path date-range))))
       (is (= #{(:concept-id in-range)} (find-granules)))))))

(deftest ^:oracle reindex-collections
  (system/only-with-real-database
   (core/disable-automatic-indexing)
   (let [collection (core/save-collection "PROV1" 1)
         ;; Small providers share a table.
         small-collection (core/save-collection "SMALL" 2)
         find-collections #(set (map :id (:refs (search/find-refs :collection {}))))]
     (core/reenable-automatic-indexing)
     (is (empty? (find-collections)))

     (is (= {:status "completed" :total_failed 0} (reindex "collections")))

     (is (= #{(:concept-id collection) (:concept-id small-collection)} (find-collections))))))

(deftest ^:oracle reindex-grids
  (system/only-with-real-database
   (core/disable-automatic-indexing)
   (let [{:keys [concept-id]} (generic/ingest-generic-document
                               nil "PROV1" "grid1" :grid generic/grid-good :post)
         find-grids #(map :concept_id
                          (-> (association-test/search-request "grids.json" "native_id=grid1")
                              :body
                              (json/parse-string true)
                              :items))]
     (core/reenable-automatic-indexing)
     (is (empty? (find-grids)))
     ;; A run skips concepts created in the second it starts.
     (Thread/sleep 1000)

     (is (= {:status "completed" :total_failed 0} (reindex "grids")))

     (is (= [concept-id] (find-grids))))))

(deftest ^:oracle reindex-associated-service
  (system/only-with-real-database
   (let [token (echo-util/login (system/context) "user1")
         {coll-id :concept-id} (data2-core/ingest
                                "PROV1"
                                (data2-collection/collection {:entry-title "coll1"})
                                {:validate-keywords false})
         ;; The date is old because a run skips concepts created in the second it starts.
         {service-id :concept-id} (core/save-service 1 {:revision-date "2000-01-01T10:00:00Z"})
         find-associations #(:associations (association-test/get-associations-and-details
                                            "services.umm_json" (str "concept_id=" service-id)
                                            :collections true))]
     (index/wait-until-indexed)
     (core/disable-automatic-indexing)
     (is (= 200 (:status (association-util/associate-by-concept-ids
                          token service-id [{:concept-id coll-id}]))))
     (core/reenable-automatic-indexing)
     (is (empty? (find-associations)))

     (is (= {:status "completed" :total_failed 0} (reindex "services")))

     (is (= [coll-id] (find-associations))))))
