(ns cmr.indexer.test.services.autocomplete-suggestions
  "Integration tests for merging autocomplete suggestions in elasticsearch."
  (:require
   [clojure.data.codec.base64 :as b64]
   [clojure.test :refer :all]
   [cmr.common.test.test-util :as tu]
   [cmr.elastic-utils.config :as es-config]
   [cmr.elastic-utils.connect :as es]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.es-index-helper :as esi]
   [cmr.indexer.data.elasticsearch :as es-data]
   [cmr.indexer.data.index-set :as idx-set]))

(def ^:private index "autocomplete_suggestion_tests")

(def ^:private context (atom nil))

(defn- elastic-fixture
  [f]
  (let [conn (es/try-connect {:host "localhost"
                              :port (es-config/elastic-port)
                              :admin-token (str "Basic " (b64/encode (.getBytes "password")))})]
    (reset! context {:system {:elastic {:conn conn}}})
    (esi/create conn index {:settings idx-set/autocomplete-settings
                            :mappings idx-set/autocomplete-mapping})
    (try
      (f)
      (finally
        (esi/delete conn index)))))

(use-fixtures :once (join-fixtures [tu/silence-logging-fixture elastic-fixture]))

(defn- merge-suggestion!
  "Merges one suggestion and returns the stored value, public flag and groups."
  [run-time fields public? groups]
  (let [conn (get-in @context [:system :elastic :conn])]
    (es-data/bulk-merge-autocomplete-suggestions
     @context
     [{:_index index :_id 1 :type "project" :value fields :fields fields
       :contains-public-collections public? :permitted-group-ids groups :modified run-time}])
    (esi/refresh conn index)
    (-> (es-helper/doc-get conn index nil "1")
        :_source
        (select-keys [:value :contains-public-collections :permitted-group-ids]))))

(deftest merge-autocomplete-suggestions-test
  (let [run1 "2026-12-10T13:20:00.000Z"
        run2 "2026-12-11T13:20:00.000Z"]
    (merge-suggestion! run1 "TEMPO" false ["AG1"])
    (testing "another provider in the same run merges into the stored suggestion"
      (is (= {:value "TEMPO" :contains-public-collections true :permitted-group-ids ["AG1" "AG2"]}
             (merge-suggestion! run1 "Tempo" true ["AG2"]))))
    (testing "a different value with the same _id in the same run never mixes permissions"
      (is (= {:value "ALPHA" :contains-public-collections false :permitted-group-ids ["AG3"]}
             (merge-suggestion! run1 "ALPHA" false ["AG3"]))))
    (testing "a newer run replaces the stored suggestion"
      (is (= {:value "TEMPO" :contains-public-collections false :permitted-group-ids ["AG4"]}
             (merge-suggestion! run2 "TEMPO" false ["AG4"]))))
    (testing "an older run is ignored"
      (is (= {:value "TEMPO" :contains-public-collections false :permitted-group-ids ["AG4"]}
             (merge-suggestion! run1 "TEMPO" true ["AG5"]))))))

(deftest merge-autocomplete-suggestions-failure-test
  (let [conn (get-in @context [:system :elastic :conn])
        doc (fn [id]
              {:_index index :_id id :type "project" :value "MODIS" :fields "MODIS"
               :contains-public-collections true :permitted-group-ids []
               :modified "2026-12-10T13:20:00.000Z"})]
    (with-redefs [es-data/max-bulk-operations-per-request (constantly 1)]
      (testing "a suggestion elastic rejects is counted and doesn't stop the next batch"
        (is (= 1 (es-data/bulk-merge-autocomplete-suggestions
                  @context [(assoc (doc 2) :unmapped-field "x") (doc 3)])))
        (esi/refresh conn index)
        (is (= "MODIS" (get-in (es-helper/doc-get conn index nil "3") [:_source :value])))))))
