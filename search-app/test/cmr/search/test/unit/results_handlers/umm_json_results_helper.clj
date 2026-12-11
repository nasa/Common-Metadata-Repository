(ns cmr.search.test.unit.results-handlers.umm-json-results-helper
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is]]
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
