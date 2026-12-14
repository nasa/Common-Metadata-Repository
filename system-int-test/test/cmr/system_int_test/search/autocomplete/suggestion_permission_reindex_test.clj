(ns cmr.system-int-test.search.autocomplete.suggestion-permission-reindex-test
  "Tests that autocomplete suggestions maintain correct public visibility during reindexing."
  (:require
   [clojure.test :refer :all]
   [cmr.mock-echo.client.echo-util :as e]
   [cmr.system-int-test.data2.core :as d]
   [cmr.system-int-test.data2.umm-spec-collection :as data-umm-spec]
   [cmr.system-int-test.system :as s]
   [cmr.system-int-test.utils.index-util :as index]
   [cmr.system-int-test.utils.ingest-util :as ingest]
   [cmr.system-int-test.utils.search-util :as search]
   [cmr.transmit.config :as transmit-config]))

(defn extract-autocomplete-values
  [response]
  (is (contains? response :feed) (pr-str response))
  (->> (get-in response [:feed :entry])
       (map :value)
       set))

(use-fixtures :each (join-fixtures
                     [(ingest/reset-fixture {"provguid1" "PROV1" "provguid2" "PROV2"}
                                            {:grant-all-search? false})]))

(defn- reindex-permissions-and-suggestions
  []
  (index/wait-until-indexed)
  ;; Its collection reindex events make the indexer reload the ACLs the suggestion reindex reads.
  (ingest/reindex-collection-permitted-groups transmit-config/mock-echo-system-token)
  (index/wait-until-indexed)
  (index/reindex-suggestions)
  (index/wait-until-indexed)
  (search/clear-caches))

(defn- suggestions
  [q token]
  (extract-autocomplete-values
   (search/get-autocomplete-json (str "q=" q) (when token {:headers {:authorization token}}))))

(defn- ingest-project-collection
  [provider title project]
  (d/ingest-umm-spec-collection
   provider
   (data-umm-spec/collection
    {:EntryTitle title
     :ShortName title
     :Projects [(data-umm-spec/project project "Project")]})
   {:format :umm-json
    :validate-keywords false}))

(deftest suggestion-shared-across-providers-test
  ;; Each value is public in only one provider, so a last-writer-wins index hides one of them.
  (doseq [[provider public-project restricted-project] [["PROV1" "SHARED-A" "SHARED-B"]
                                                        ["PROV2" "SHARED-B" "SHARED-A"]]]
    (ingest-project-collection provider (str provider " public") public-project)
    (ingest-project-collection provider (str provider " restricted") restricted-project)
    (e/grant-guest (s/context)
                   (e/coll-catalog-item-id provider (e/coll-id [(str provider " public")])))
    (e/grant-registered-users (s/context)
                              (e/coll-catalog-item-id provider (e/coll-id [(str provider " restricted")]))))
  (reindex-permissions-and-suggestions)

  (is (= #{"SHARED-A" "SHARED-B"} (suggestions "shared&type[]=project" nil))))

(deftest group-restricted-suggestion-test
  (let [group1 (e/get-or-create-group (s/context) "group1")
        group2 (e/get-or-create-group (s/context) "group2")
        group1-token (e/login (s/context) "member1" [group1])
        group2-token (e/login (s/context) "member2" [group2])
        registered-token (e/login (s/context) "registered-user")]
    ;; Both collections carry GROUPPROJ, so its one suggestion lists both groups.
    (doseq [[group title] [[group1 "Group1 Collection"] [group2 "Group2 Collection"]]]
      (ingest-project-collection "PROV2" title "GROUPPROJ")
      (e/grant-group (s/context) group (e/coll-catalog-item-id "PROV2" (e/coll-id [title]))))
    (ingest-project-collection "PROV2" "Registered Collection" "REGPROJ")
    (e/grant-registered-users (s/context)
                              (e/coll-catalog-item-id "PROV2" (e/coll-id ["Registered Collection"])))
    (reindex-permissions-and-suggestions)

    (testing "members of either group see the group suggestion, with a type filter"
      (doseq [token [group1-token group2-token]]
        (is (= #{"GROUPPROJ"} (suggestions "GROUPPROJ&type[]=project" token)))))
    (testing "a registered user in no group sees registered suggestions only"
      (is (= #{"REGPROJ"} (suggestions "REGPROJ" registered-token)))
      (is (empty? (suggestions "GROUPPROJ" registered-token))))
    (testing "guests see neither"
      (is (empty? (suggestions "REGPROJ" nil)))
      (is (empty? (suggestions "GROUPPROJ" nil))))))

(deftest access-value-restricted-suggestion-test
  (let [group1 (e/get-or-create-group (s/context) "group1")
        group1-token (e/login (s/context) "member1" [group1])]
    ;; ACLs that filter on access value need the parsed collection, not just its entry title.
    (doseq [[provider project] [["PROV1" "AVGUEST"] ["PROV2" "AVGROUP"]]]
      (d/ingest-umm-spec-collection
       provider
       (data-umm-spec/collection
        {:EntryTitle (str provider " restricted")
         :ShortName (str provider " restricted")
         :Projects [(data-umm-spec/project project "Project")]
         :AccessConstraints (data-umm-spec/access-constraints {:Value 5 :Description "Restricted"})})
       {:format :umm-json
        :validate-keywords false}))
    (e/grant-guest (s/context)
                   (e/coll-catalog-item-id "PROV1" (e/coll-id nil {:include_undefined_value true})))
    (e/grant-group (s/context) group1
                   (e/coll-catalog-item-id "PROV2" (e/coll-id nil {:min_value 1 :max_value 10})))
    (reindex-permissions-and-suggestions)

    (testing "a guest ACL for collections without an access value doesn't cover one with a value"
      (is (empty? (suggestions "AVGUEST" nil))))
    (testing "an access value range grants the group"
      (is (= #{"AVGROUP"} (suggestions "AVGROUP" group1-token))))))

(deftest reindex-preserves-public-project-suggestions-test
  (testing "Reindexing with public then private collections preserves public visibility"
    (let [_ (d/ingest-umm-spec-collection
            "PROV1"
            (data-umm-spec/collection
             {:EntryTitle "Public Collection"
              :ShortName "PUBLIC-1"
              :Version "V1"
              :Projects [(data-umm-spec/project "TESTPROJ" "Test Project")]})
            {:format :umm-json
             :validate-keywords false})

          _ (e/grant-guest (s/context)
                          (e/coll-catalog-item-id "PROV1" (e/coll-id ["Public Collection"])))]

      (reindex-permissions-and-suggestions)

      (testing "TESTPROJ visible for logged-out users after initial indexing"
        (let [results (search/get-autocomplete-json "q=TESTPROJ&type[]=project")]
          (is (contains? (extract-autocomplete-values results) "TESTPROJ"))))

      (let [_ (d/ingest-umm-spec-collection
              "PROV1"
              (data-umm-spec/collection
               {:EntryTitle "Restricted Collection"
                :ShortName "RESTRICTED-1"
                :Version "V2"
                :Projects [(data-umm-spec/project "TESTPROJ" "Test Project")]})
              {:format :umm-json
               :validate-keywords false})]

        (reindex-permissions-and-suggestions)

        (testing "TESTPROJ remains visible after reindexing with private collection"
          (let [results (search/get-autocomplete-json "q=TESTPROJ&type[]=project")]
            (is (contains? (extract-autocomplete-values results) "TESTPROJ"))))))))

(deftest reindex-preserves-public-science-keywords-test
  (testing "Reindexing with public then private collections preserves science keyword visibility"
    (let [test-science-keyword {:Category "EARTH SCIENCE"
                                :Topic "ATMOSPHERE"
                                :Term "CLOUDS"}
          _ (d/ingest-umm-spec-collection
             "PROV1"
             (data-umm-spec/collection
              {:EntryTitle "Public Science Collection"
               :ShortName "PUBLIC-SCI-1"
               :Version "V1"
               :ScienceKeywords [test-science-keyword]})
             {:format :umm-json
              :validate-keywords false})

          _ (e/grant-guest (s/context)
                           (e/coll-catalog-item-id "PROV1" (e/coll-id ["Public Science Collection"])))]

      (reindex-permissions-and-suggestions)

      (testing "Science keyword visible for logged-out users after initial indexing"
        (let [results (search/get-autocomplete-json "q=CLOUDS&type[]=science_keywords")]
          (is (contains? (extract-autocomplete-values results) "CLOUDS"))))

      (let [_ (d/ingest-umm-spec-collection
               "PROV1"
               (data-umm-spec/collection
                {:EntryTitle "Restricted Science Collection"
                 :ShortName "RESTRICTED-SCI-1"
                 :Version "V2"
                 :ScienceKeywords [test-science-keyword]})
               {:format :umm-json
                :validate-keywords false})]

        (reindex-permissions-and-suggestions)

        (testing "Science keyword remains visible after reindexing with private collection"
          (let [results (search/get-autocomplete-json "q=CLOUDS&type[]=science_keywords")]
            (is (contains? (extract-autocomplete-values results) "CLOUDS"))))))))
