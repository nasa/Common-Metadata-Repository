(ns cmr.search.test.unit.results-handlers.umm-json-results-helper
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [cmr.common.mime-types :as mt]
   [cmr.common.services.search.query-model :as qm]
   [cmr.search.data.metadata-retrieval.metadata-cache :as metadata-cache]
   [cmr.search.data.metadata-retrieval.metadata-transformer :as metadata-transformer]
   [cmr.search.results-handlers.granules-umm-json-results-handler]
   [cmr.search.results-handlers.umm-json-results-helper :as results-helper]))

(deftest encoded-json-test
  (let [umm (str "{\n  \"GranuleUR\": \"caf\\u00e9 \\\"G1\\\"\",\n"
                 "  \"Size\": 1.50E-7,\n"
                 "  \"Count\": 12345678901234567890,\n"
                 "  \"Flags\": [true, null, {\"Empty\": []}]\n}")]
    (is (= (json/generate-string {:umm (json/decode umm)})
           (json/generate-string {:umm (results-helper/encoded-json umm)}))
        "Writes the same compact JSON as decoding and re-encoding")
    (doseq [blank [nil "" "  \n"]]
      (is (= "{\"umm\":null}" (json/generate-string {:umm (results-helper/encoded-json blank)}))))))

(deftest raw-json-test
  (testing "writes JSON exactly as it is"
    (is (= "{\"umm\":{\"a\": 1.50},\"b\":2}"
           (json/generate-string (array-map :umm (results-helper/raw-json "{\"a\": 1.50}") :b 2)))))
  (testing "blank JSON is written as null"
    (doseq [blank [nil "" "  \n"]]
      (is (= "{\"umm\":null}" (json/generate-string {:umm (results-helper/raw-json blank)}))))))

(def echo10-granule
  "<Granule>
     <GranuleUR>caf\u00e9 &quot;G1&quot; \\ / &lt;1&gt;</GranuleUR>
     <InsertTime>2020-01-01T00:00:00Z</InsertTime>
     <LastUpdate>2020-01-02T00:00:00Z</LastUpdate>
     <Collection><ShortName>short</ShortName><VersionId>1</VersionId></Collection>
     <DataGranule>
       <SizeMBDataGranule>0.00000015</SizeMBDataGranule>
       <DayNightFlag>DAY</DayNightFlag>
       <ProductionDateTime>2020-01-01T00:00:00Z</ProductionDateTime>
     </DataGranule>
     <CloudCover>12.50</CloudCover>
   </Granule>")

(deftest converted-metadata-is-compact-test
  (let [umm (metadata-transformer/transform
             nil
             {:concept-type :granule :concept-id "G1-PROV1" :format mt/echo10 :metadata echo10-granule}
             {:format :umm-json :version "1.6.5"})]
    (is (= (json/generate-string (results-helper/encoded-json umm))
           (json/generate-string (results-helper/raw-json umm)))
        "Copying metadata converted from XML is the same as parsing it and writing it again")))

(defn- granule-items
  "Returns the items in the UMM JSON response for granules in elastic search with the given concept id
  and metadata format pairs, when the given concepts are found."
  [id-formats concepts]
  (with-redefs [metadata-cache/get-formatted-concept-revisions (constantly concepts)]
    (let [query (qm/query {:concept-type :granule :result-format {:format :umm-json-results
                                           :version "1.6.5"}})
          matches (for [[id metadata-format] id-formats]
                    {:_id id
                     :_version 1
                     :_source {:concept-id id :revision-id 1 :metadata-format metadata-format}})]
      (-> (results-helper/query-elastic-results->query-results
           nil :granule query {:hits {:total {:value 1} :hits matches}})
          :items
          json/generate-string))))

(deftest granule-items-test
  (testing "only metadata converted from XML is copied without being parsed"
    (is (= ["{\"a\": 1}" "{\"b\":2}" "{\"c\": 3}"]
           (map second
                (re-seq #"\"umm\":(\{.*?\})"
                        (granule-items [["G1" "echo10"] ["G2" "umm-json"] ["G3" "iso-smap"]]
                                       [{:concept-id "G1" :revision-id 1 :metadata "{\"a\": 1}"}
                                        {:concept-id "G2" :revision-id 1 :metadata "{\"b\": 2}"}
                                        {:concept-id "G3" :revision-id 1 :metadata "{\"c\": 3}"}]))))))
  (testing "metadata is paired with its own granule when a concept is missing"
    (is (= [["G1" {:a 1}] ["G2" nil] ["G3" {:c 3}]]
           (map (juxt (comp :concept-id :meta) :umm)
                (json/decode
                 (granule-items [["G1" "umm-json"] ["G2" "umm-json"] ["G3" "echo10"]]
                                [{:concept-id "G1" :revision-id 1 :metadata "{\"a\":1}"}
                                 {:concept-id "G3" :revision-id 1 :metadata "{\"c\":3}"}])
                 true)))))
  (testing "deleted granules have no umm"
    (is (= [[:meta]]
           (map keys (json/decode (granule-items [["G1" "echo10"]]
                                                 [{:concept-id "G1" :revision-id 1 :deleted true}])
                                  true))))))
