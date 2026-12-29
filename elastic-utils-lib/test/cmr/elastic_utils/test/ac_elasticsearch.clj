(ns cmr.elastic-utils.test.ac-elasticsearch
  "Tests for the cmr.elastic-utils.search.ac-elasticsearch namespace"
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.elastic-utils.config :as es-config]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.search.ac-elasticsearch :as ac-elasticsearch]))

(deftest bulk-index-documents-test
  (let [bulk-index (fn [response]
                     (with-redefs [es-helper/bulk (constantly response)]
                       (ac-elasticsearch/bulk-index-documents
                        {} [{:_id "ACL1-CMR" :_index "acls"}] es-config/elastic-name)))]
    (testing "version conflicts are ignored"
      (is (nil? (bulk-index {:items [{:index {:_id "ACL1-CMR" :status 409}}]}))))
    (testing "throws when a document fails"
      (is (thrown? Exception (bulk-index {:items [{:index {:_id "ACL1-CMR" :status 400}}]}))))
    (testing "throws when the request itself fails"
      (is (thrown? Exception (bulk-index {:status 502 :error "<html>Bad Gateway</html>"}))))))
