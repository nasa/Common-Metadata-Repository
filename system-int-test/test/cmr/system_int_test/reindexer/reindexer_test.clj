(ns cmr.system-int-test.reindexer.reindexer-test
  "Integration test for the runs of the reindexer app."
  (:require
   [cheshire.core :as json]
   [clj-http.client :as client]
   [clj-time.core :as t]
   [clojure.test :refer [deftest is use-fixtures]]
   [cmr.mock-echo.client.echo-util :as echo-util]
   [cmr.system-int-test.bootstrap.bulk-index.core :as core]
   [cmr.system-int-test.data2.collection :as data2-collection]
   [cmr.system-int-test.data2.core :as data2-core]
   [cmr.system-int-test.search.misc.generic-association-test :as association-test]
   [cmr.system-int-test.system :as system]
   [cmr.system-int-test.utils.association-util :as association-util]
   [cmr.system-int-test.utils.index-util :as index]
   [cmr.system-int-test.utils.ingest-util :as ingest]
   [cmr.system-int-test.utils.search-util :as search]
   [cmr.system-int-test.utils.url-helper :as url]
   [cmr.transmit.config :as transmit-config]))

(use-fixtures :each (ingest/reset-fixture {"provguid1" "PROV1"}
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
  "Starts a run, waits until its job has ended and returns the job."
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
            job))))))

(deftest ^:oracle reindex-provider-granules
  (system/only-with-real-database
   (let [collection (core/save-collection "PROV1" 1)
         deleted (core/save-granule "PROV1" 1 collection)
         _ (index/wait-until-indexed)
         _ (core/disable-automatic-indexing)
         missing (core/save-granule "PROV1" 2 collection)
         _ (core/delete-concept deleted)
         _ (core/reenable-automatic-indexing)
         find-granules #(map :id (:refs (search/find-refs :granule {:provider "PROV1"})))]
     (is (= [(:concept-id deleted)] (find-granules)))

     (is (= {:status "completed" :total_failed 0}
            (select-keys (reindex "granules/provider/PROV1") [:status :total_failed])))

     (is (= [(:concept-id missing)] (find-granules)))
     (is (= [(:concept-id deleted)]
            (map :concept-id
                 (json/parse-string
                  (:body (search/find-deleted-granules
                          {:revision_date (str (t/minus (t/now) (t/days 1)))}))
                  true)))))))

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

     (is (= {:status "completed" :total_failed 0}
            (select-keys (reindex "services") [:status :total_failed])))

     (is (= [coll-id] (find-associations))))))
