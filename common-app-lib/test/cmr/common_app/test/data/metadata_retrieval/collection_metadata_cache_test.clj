(ns cmr.common-app.test.data.metadata-retrieval.collection-metadata-cache-test
  "Unit tests for the collection metadata cache functions"
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.common-app.data.metadata-retrieval.collection-metadata-cache :as cmc]
   [cmr.common.mime-types :as mt]))

(deftest concepts-without-xml-processing-inst-test
  (let [xml {:concept-id "C1" :format mt/echo10 :metadata "<?xml version=\"1.0\"?><a/>"}
        clean-xml (assoc xml :metadata "<a/>")
        json {:concept-id "C2"
              :format (mt/with-version mt/umm-json "1.17")
              :metadata "{\"a\":\"<?b?>\"}"}]
    (testing "processing instructions are removed from XML"
      (is (= [clean-xml] (cmc/concepts-without-xml-processing-inst [xml]))))
    (testing "JSON is unchanged"
      (is (= [json json] (cmc/concepts-without-xml-processing-inst [json json]))))
    (testing "a mix of formats"
      (is (= [json clean-xml json] (cmc/concepts-without-xml-processing-inst [json xml json]))))
    (testing "no concepts"
      (is (empty? (cmc/concepts-without-xml-processing-inst []))))))
