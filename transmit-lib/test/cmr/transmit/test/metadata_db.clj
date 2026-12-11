(ns cmr.transmit.test.metadata-db
  "These tests will check the functions in cmr.transmit.metadata-db. The client-id tests will not
   check the functionality of the function called, but instead will check that the request includes
   a client id. To do this the client/request object will be mocked and the mocked function will
   contain a test for the client-id"
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [clj-http.client :as client]
   [cmr.common.util :refer [are3]]
   [cmr.transmit.connection :as conn]
   [cmr.transmit.metadata-db :as mdb]))

(deftest metadata-db-client-id-tests
  (testing "tests provider functions in metadata db to ensure that client id passes through"
      (are3
       [func expected given]
       (let [context {:system {:search-connection
                               {:protocol "http" :host "localhost" :port "3001" :context ""}}}
             action-tester (fn [arg]
                             (is (= "cmr-internal" (:client-id (:headers arg)))
                                 (format "Failed testing %s" (:url arg)))
                             {:status expected :body "{}" :headers {"CMR-Hits" "42"}})]
         (with-redefs [client/request action-tester]
           (let [result (func context given)]
             (is (= expected (:status result)) result))))

       "Create test"
       #'cmr.transmit.metadata-db/create-provider-raw
       200 "prov-01"

       "Read test"
       #'cmr.transmit.metadata-db/read-provider
       200 "prov-01"

       "Update test"
       #'cmr.transmit.metadata-db/update-provider-raw
       200 "prov-01"

       "Delete test"
       #'cmr.transmit.metadata-db/delete-provider-raw
       200 "prov-01")))

(deftest large-concept-metadata-test
  (let [length 20000001
        concept {:concept-id "C1-PROV1"
                 :concept-type "collection"
                 :metadata (String. (char-array length \x))}
        context {:system {:metadata-db-connection
                          (conn/create-app-connection
                           {:protocol "http" :host "localhost" :port 3001 :context ""})}}]
    (are3
     [body get-concept]
     (with-redefs [client/request (constantly {:status 200
                                               :headers {"content-type" "application/json"}
                                               :body (json/generate-string body)})]
       (let [{:keys [concept-type metadata]} (get-concept)]
         (is (= [:collection length] [concept-type (count metadata)]))))

     "List of concepts"
     [concept] #(first (mdb/get-concept-revisions context [["C1-PROV1" 1]]))

     "Single concept"
     concept #(mdb/get-concept context "C1-PROV1" 1))))
