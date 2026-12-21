(ns cmr.system-int-test.bootstrap.bulk-index.associations-test
  "Integration test for bulk indexing concepts with their associations."
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [cmr.common.util :refer [are3]]
   [cmr.mock-echo.client.echo-util :as echo-util]
   [cmr.system-int-test.bootstrap.bulk-index.core :as core]
   [cmr.system-int-test.data2.collection :as data2-collection]
   [cmr.system-int-test.data2.core :as data2-core]
   [cmr.system-int-test.search.misc.generic-association-test :as association-test]
   [cmr.system-int-test.system :as system]
   [cmr.system-int-test.utils.association-util :as association-util]
   [cmr.system-int-test.utils.bootstrap-util :as bootstrap]
   [cmr.system-int-test.utils.generic-util :as generic]
   [cmr.system-int-test.utils.index-util :as index]
   [cmr.system-int-test.utils.ingest-util :as ingest]
   [cmr.system-int-test.utils.metadata-db-util :as mdb]
   [cmr.system-int-test.utils.search-util :as search]
   [cmr.system-int-test.utils.service-util :as service-util]
   [cmr.system-int-test.utils.tool-util :as tool-util]
   [cmr.system-int-test.utils.variable-util :as variable-util]))

(use-fixtures :each (ingest/reset-fixture {"provguid1" "PROV1"}
                                          {:grant-all-ingest? true
                                           :grant-all-search? true
                                           :grant-all-access-control? false}))

(deftest ^:oracle bulk-index-with-associations
  (system/only-with-real-database
   (let [token (echo-util/login (system/context) "user1")
         coll-id (:concept-id (data2-core/ingest "PROV1"
                                                 (data2-collection/collection {:entry-title "coll1"})
                                                 {:validate-keywords false}))
         grid (generic/ingest-generic-document nil "PROV1" "grid1" :grid generic/grid-good :post)
         service (service-util/ingest-service-with-attrs {:native-id "serv1" :Name "service1"})
         tool (tool-util/ingest-tool-with-attrs {:native-id "tool1" :Name "tool1"})
         _ (index/wait-until-indexed)
         variable (variable-util/ingest-variable-with-association
                   (variable-util/make-variable-concept {:Name "variable1"}
                                                        {:native-id "var1"
                                                         :coll-concept-id coll-id}))]
     (index/wait-until-indexed)
     (core/disable-automatic-indexing)
     (is (= [200 200 200]
            (map :status
                 [(association-util/associate-by-concept-ids
                   token (:concept-id service) [{:concept-id coll-id}])
                  (association-util/associate-by-concept-ids
                   token (:concept-id tool) [{:concept-id coll-id}])
                  (association-util/generic-associate-by-concept-ids-revision-ids
                   token (:concept-id variable) (:revision-id variable)
                   [(select-keys grid [:concept-id :revision-id])])])))
     (core/reenable-automatic-indexing)

     (bootstrap/bulk-index-services)
     (bootstrap/bulk-index-tools)
     (bootstrap/bulk-index-variables)
     (index/wait-until-indexed)

     (are3 [endpoint native-id associated-type associated-id]
       (is (= [associated-id]
              (:associations (association-test/get-associations-and-details
                              endpoint (str "native_id=" native-id) associated-type true))))

       "service to collection"
       "services.umm_json" "serv1" :collections coll-id

       "tool to collection"
       "tools.umm_json" "tool1" :collections coll-id

       "variable to collection"
       "variables.umm_json" "var1" :collections coll-id

       "variable to grid"
       "variables.umm_json" "var1" :grids (:concept-id grid)))))

(deftest ^:oracle bulk-index-old-revisions-of-associated-concepts
  (system/only-with-real-database
   (let [token (echo-util/login (system/context) "user1")
         ingest-revisions (fn [ingest-fn]
                            (ingest-fn "one")
                            (let [{:keys [concept-id revision-id]} (ingest-fn "two")]
                              {:concept-id concept-id
                               :revision-date (:revision-date (mdb/get-concept concept-id revision-id))}))
         coll (ingest-revisions
               #(data2-core/ingest "PROV1"
                                   (data2-collection/collection {:entry-title "coll1" :summary %})
                                   {:validate-keywords false}))
         service (ingest-revisions
                  #(service-util/ingest-service-with-attrs
                    {:native-id "serv1" :Name "service1" :LongName %}))
         latest-revision (fn [concept-type concept-id]
                           (get-in (search/find-concepts-umm-json concept-type {:concept-id concept-id})
                                   [:results :items 0 :meta :revision-id]))]
     (index/wait-until-indexed)
     (is (= 200 (:status (association-util/associate-by-concept-ids
                          token (:concept-id service) [{:concept-id (:concept-id coll)}]))))
     (index/wait-until-indexed)

     ;; The end of the range is exclusive, so each run finds only the first revision of its concept.
     ;; The collection is last because the service's range includes both of its revisions.
     (doseq [{:keys [revision-date]} [service coll]]
       (bootstrap/bulk-index-between-date-time "2000-01-01T00:00:00Z" revision-date))
     (index/wait-until-indexed)

     (is (= 2 (latest-revision :collection (:concept-id coll))))
     (is (= 2 (latest-revision :service (:concept-id service)))))))
