(ns cmr.indexer.test.services.autocomplete
  "Tests for index service"
  (:require
   [clojure.test :refer :all]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common.util :refer [are3]]
   [cmr.indexer.data.concept-parser :as cp]
   [cmr.indexer.data.concepts.collection.humanizer :as humanizer]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as idx-set]
   [cmr.indexer.services.autocomplete :as autocomplete]
   [cmr.transmit.metadata-db :as meta-db]))

(deftest anti-value-test
  "Tests the anti-value-suggestion function. When certain values exist in the values field in the
  autocomplete document, they need to be removed. This test tests the function that determines if
  a value fits that criteria."

  (are3 [doc result]
    (is (= result (autocomplete/anti-value-suggestion? doc)))

    "Testing that the word of not is not an anti-value."
    {:value "not"} false

    "Testing other types of keyword that contains the value of not is also not an anti-value."
    {:value "Nothofagus"} false

    "Testing other types of keyword that contains the value of not is also not an anti-value part 2."
    {:value "Notothenioids"} false

    "Testing that none is an anti value."
    {:value "none"} true

    "Testing that not applicable is an anti value."
    {:value "not applicable"} true

    "Testing that not provided is an anti value."
    {:value "not provided"} true

    "Testing that an empty string is an anti value."
    {:value ""} true

    "Testing that a string of spaces is an anti value."
    {:value "      "} true

    "Testing that carrage returns and tabs are anti values."
    {:value "\n\t"} true

    "Testing that nil is an anti value."
    {:value nil} true))

(def humanized-fields
  [{:permissions ["guest" "registered"]
    :granule-data-format-humanized [],
    :instrument-sn-humanized [{:value-lowercase "atm",
                               :value "ATM",
                               :priority 0}
                              {:value-lowercase "lvis",
                               :value "lVIs",
                               :priority 0}]
    :science-keywords-humanized [{:topic-lowercase "topic1",
                                  :category "Earth Science",
                                  :variable-level-2 "Level1-2",
                                  :category-lowercase "earth science",
                                  :detailed-variable "Detail1",
                                  :topic "Topic1",
                                  :variable-level-1-lowercase "level1-1",
                                  :term "Term1",
                                  :variable-level-2-lowercase "level1-2",
                                  :variable-level-3-lowercase "level1-3",
                                  :term-lowercase "term1",
                                  :variable-level-1 "Level1-1",
                                  :detailed-variable-lowercase "detail1",
                                  :variable-level-3 "Level1-3"}
                                 {:topic-lowercase "popular",
                                  :category "Earth Science",
                                  :variable-level-2 "Level2-2",
                                  :category-lowercase "earth science",
                                  :detailed-variable "Universal",
                                  :topic "Popular",
                                  :variable-level-1-lowercase "level2-1",
                                  :term "Extreme",
                                  :variable-level-2-lowercase "level2-2",
                                  :variable-level-3-lowercase nil,
                                  :term-lowercase "extreme",
                                  :variable-level-1 "Level2-1",
                                  :detailed-variable-lowercase "universal",
                                  :variable-level-3 nil}]
    :id "C1200000012-PROV1",
    :platforms2-humanized [{:category "Earth Observation Satellites",
                            :short-name "DIADEM-1D",
                            :uuid-lowercase "143a5181-7601-4cc7-96d1-2b1a04b08fa7",
                            :category-lowercase "earth observation satellites",
                            :long-name-lowercase nil,
                            :short-name-lowercase "diadem-1d",
                            :basis "Space-based Platforms",
                            :basis-lowercase "space-based platforms",
                            :sub-category "DIADEM",
                            :long-name nil,
                            :uuid "143a5181-7601-4cc7-96d1-2b1a04b08fa7",
                            :sub-category-lowercase "diadem"}
                           {:category "Earth Observation Satellites",
                            :short-name "DMSP 5B/F3",
                            :uuid-lowercase "7ed12e98-95b1-406c-a58a-f4bbfa405269",
                            :category-lowercase "earth observation satellites",
                            :long-name-lowercase "defense meteorological satellite program-f3",
                            :short-name-lowercase "dmsp 5b/f3",
                            :basis "Space-based Platforms",
                            :basis-lowercase "space-based platforms",
                            :sub-category "Defense Meteorological Satellite Program(DMSP)",
                            :long-name "Defense Meteorological Satellite Program-F3",
                            :uuid "7ed12e98-95b1-406c-a58a-f4bbfa405269",
                            :sub-category-lowercase "defense meteorological satellite program(dmsp)"}
                           {:category "Earth Observation Satellites",
                            :short-name "Terra",
                            :uuid-lowercase "80eca755-c564-4616-b910-a4c4387b7c54",
                            :category-lowercase "earth observation satellites",
                            :long-name-lowercase "earth observing system, terra (am-1)",
                            :short-name-lowercase "terra",
                            :basis "Space-based Platforms",
                            :basis-lowercase "space-based platforms",
                            :sub-category nil,
                            :long-name "Earth Observing System, Terra (AM-1)",
                            :uuid "80eca755-c564-4616-b910-a4c4387b7c54",
                            :sub-category-lowercase nil}]
    :processing-level-id-humanized [{:value-lowercase "pl1",
                                     :value "PL1",
                                     :priority 0}]
    :project-sn-humanized [{:value-lowercase "proj1",
                            :value "proj1",
                            :priority 0}
                           {:value-lowercase "proj2",
                            :value "PROJ2",
                            :priority 0}]
    :organization-humanized [{:value-lowercase "not provided",
                              :value "Not provided",
                              :priority 0}]}])

(def expected-suggestion-docs
  [{:_id 1295773924,
    :value "ATM",
    :fields "ATM",
    :type "instrument",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id -1158917897,
    :value "lVIs",
    :fields "lVIs",
    :type "instrument",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id -2001466745,
    :value "Detail1",
    :fields "Topic1:Term1:Level1-1:Level1-2:Level1-3:Detail1",
    :type "science_keywords",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id 736408225,
    :value "Universal",
    :fields "Popular:Extreme:Level2-1:Level2-2::Universal",
    :type "science_keywords",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id -1020268039,
    :value "DIADEM-1D",
    :fields "Space-based Platforms:Earth Observation Satellites:DIADEM:DIADEM-1D",
    :type "platforms",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id 525675246,
    :value "DMSP 5B/F3",
    :fields "Space-based Platforms:Earth Observation Satellites:Defense Meteorological Satellite Program(DMSP):DMSP 5B/F3",
    :type "platforms",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id 363618952,
    :value "Terra",
    :fields "Space-based Platforms:Earth Observation Satellites::Terra",
    :type "platforms",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id -1994632963,
    :value "PL1",
    :fields "PL1",
    :type "processing_level",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id 471728712,
    :value "proj1",
    :fields "proj1",
    :type "project",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}
   {:_id 57623960,
    :value "PROJ2",
    :fields "PROJ2",
    :type "project",
    :_index "1_autocomplete",
    :contains-public-collections true,
    :permitted-group-ids ["registered"]}])

(deftest get-suggestion-docs-test
  "Tests generating the suggestion or autocomplete documents from a list of humanized collections.
  This test exercises science keyword, platform, and other generic humanized elements that make up
  the autocomplete documents."

  (testing "Testing the autocomplete document creation."
     (is (= expected-suggestion-docs
            (->> humanized-fields
                 (map #(#'autocomplete/get-suggestion-docs "1_autocomplete" %))
                 flatten
                 (remove autocomplete/anti-value-suggestion?))))))

(deftest merge-suggestions-test
  (testing "copies of a suggestion are public if any is, permitted to every copy's groups"
    (let [doc (fn [fields public? groups]
                {:_id 1 :type "project" :value fields :fields fields
                 :contains-public-collections public? :permitted-group-ids groups})]
      (is (= [(doc "TEMPO" true ["AG1" "AG2" "registered"])]
             (vals (#'autocomplete/merge-suggestions
                    {}
                    [(doc "TEMPO" false ["AG1"])
                     (doc "tempo" true ["AG2"])
                     (doc "TEMPO" false ["AG1" "registered"])])))))))

(deftest collections->suggestion-docs-test
  (let [collection (fn [project date-time]
                     {:concept-id (str project "-PROV1")
                      :EntryTitle project
                      :Projects [{:ShortName project}]
                      :TemporalExtents [{:SingleDateTimes (when date-time [date-time])}]})
        suggestions (fn [collection-identifier collections]
                      (with-redefs [idx-set/get-concept-type-index-names (constantly {})
                                    acl-fetcher/get-acls
                                    (constantly
                                     [{:group-permissions [{:user-type :guest :permissions ["read"]}]
                                       :catalog-item-identity
                                       {:provider-id "PROV1"
                                        :collection-applicable true
                                        :collection-identifier collection-identifier}}])
                                    ;; Parsed UMM has no concept id.
                                    cp/parse-concept (fn [_ concept] (dissoc concept :concept-id))
                                    humanizer/collection-humanizers-elastic
                                    (fn [_ {:keys [Projects]}]
                                      {:project-sn-humanized (map (fn [p] {:value (:ShortName p)})
                                                                  Projects)})]
                        (mapv (juxt :value :contains-public-collections)
                              (#'autocomplete/collections->suggestion-docs {} collections "PROV1"))))]
    (testing "a collection whose permissions can't be determined doesn't stop the others"
      (is (= [["GOOD1" true] ["GOOD2" true]]
             (suggestions {:temporal {:start-date "2000-01-01T00:00:00Z"
                                      :stop-date "2010-01-01T00:00:00Z"
                                      :mask "intersect"}}
                          [(collection "GOOD1" "2005-01-01T00:00:00Z")
                           (collection "NO-DATES" nil)
                           (collection "GOOD2" "2005-01-01T00:00:00Z")]))))
    (testing "an acl that lists a collection's concept id applies whatever its entry title"
      (is (= [["GOOD1" true] ["GOOD2" false]]
             (suggestions {:entry-titles ["Old title"] :concept-ids ["GOOD1-PROV1"]}
                          [(collection "GOOD1" nil) (collection "GOOD2" nil)]))))))

(deftest reindex-autocomplete-suggestions-for-provider-test
  (let [doc (fn [value] {:type "project" :value value :fields value})
        reindex (fn [failing-value]
                  (let [saved (atom [])]
                    (with-redefs [autocomplete/max-pending-suggestions 1
                                  autocomplete/collections->suggestion-docs (fn [_ batch _] batch)
                                  meta-db/find-in-batches (constantly [[(doc "A") (doc "B")]
                                                                        [(doc "C") (doc "D")]
                                                                        [(doc "E")]])
                                  es/bulk-merge-autocomplete-suggestions
                                  (fn [_ docs]
                                    (swap! saved into (map :value docs))
                                    (count (filter #(= failing-value (:value %)) docs)))]
                      [(try
                         (autocomplete/reindex-autocomplete-suggestions-for-provider
                          {} "PROV1" "run")
                         (catch Exception e (.getMessage e)))
                       (sort @saved)])))]
    (are3 [failing-value result]
      (is (= [result ["A" "B" "C" "D" "E"]] (reindex failing-value)))

      "returns the number of collections when every suggestion is saved"
      nil 5

      "a failure in an early save throws after the rest of the provider is saved"
      "A" "Failed to merge 1 autocomplete suggestions for provider [PROV1]"

      "a failure in the last save throws"
      "E" "Failed to merge 1 autocomplete suggestions for provider [PROV1]")))
