(ns cmr.search.test.unit.results-handlers.atom-links
  "Tests for the links in granule ATOM and JSON responses"
  (:require
   [cheshire.core :as json]
   [clojure.data.xml :as xml]
   [clojure.test :refer [deftest is testing]]
   [cmr.common.xml :as cx]
   [cmr.search.results-handlers.atom-json-results-handler :as atom-json]
   [cmr.search.results-handlers.atom-links-results-handler :as atom-links]
   [cmr.search.results-handlers.atom-results-handler :as atom]))

(def granule-links
  "Links as they are stored in the index"
  (mapv json/generate-string
        [{:href "https://example.com/g.hdf?a=1&b=2"
          :link-type "data"
          :title "Title \"quoted\" \u00e9"
          :mime-type "application/x-hdf"
          :size 1.5}
         {:href "https://example.com/g.jpg" :link-type "browse" :title nil :mime-type "" :size nil}
         {:extra {:href "nested"} :href "https://example.com/other" :link-type "unknown"}]))

(def expected-granule-links
  [{:length "1.5"
    :rel "http://esipfed.org/ns/fedsearch/1.1/data#"
    :type "application/x-hdf"
    :title "Title \"quoted\" \u00e9"
    :hreflang "en-US"
    :href "https://example.com/g.hdf?a=1&b=2"}
   {:rel "http://esipfed.org/ns/fedsearch/1.1/browse#"
    :hreflang "en-US"
    :href "https://example.com/g.jpg"}
   {:hreflang "en-US" :href "https://example.com/other"}])

(def collection-links
  [{:href "https://example.com/g.hdf?a=1&b=2" :link-type "data" :mime-type nil :size "7MB"}
   {:href "https://example.com/c.jpg" :link-type "browse" :mime-type nil :size nil}])

(def expected-inherited-links
  [{:inherited true
    :length "7MB"
    :rel "http://esipfed.org/ns/fedsearch/1.1/data#"
    :hreflang "en-US"
    :href "https://example.com/g.hdf?a=1&b=2"}])

(defn- with-inherited-links
  [references]
  (with-redefs [atom-links/find-collection-atom-links (constantly {"C1" collection-links})]
    (atom/add-inherited-links nil references)))

(defn- json-links
  [reference]
  (-> (atom-json/atom-reference->json nil :granule reference)
      json/generate-string
      (json/decode true)
      :links))

(defn- xml-links
  [reference]
  (-> (xml/element :feed
                   atom/ATOM_HEADER_ATTRIBUTES
                   (atom/atom-reference->xml-element nil :granule reference))
      xml/emit-str
      cx/parse-str
      (cx/elements-at-path [:entry :link])))

(deftest granule-links-test
  (let [[with-links without-granule-links without-collection]
        (with-inherited-links [{:collection-concept-id "C1" :atom-links granule-links}
                               {:collection-concept-id "C1"}
                               {:collection-concept-id "C2" :atom-links granule-links}])]
    (testing "granule links are followed by the non-browse links of the collection"
      (is (= (concat expected-granule-links expected-inherited-links) (json-links with-links)))
      (is (= (concat expected-granule-links
                     (map #(assoc % :inherited "true") expected-inherited-links))
             (map :attrs (xml-links with-links))))
      (is (= [false false false true]
             (map #(some? (cx/element-at-path % [:inherited])) (xml-links with-links)))))
    (testing "only inherited links"
      (is (= expected-inherited-links (json-links without-granule-links))))
    (testing "only granule links"
      (is (= expected-granule-links (json-links without-collection))))
    (testing "fields are written in a consistent order"
      (is (= (json/generate-string (first expected-granule-links))
             (second (re-find #"\"links\":\[(\{.*?\})"
                              (json/generate-string
                               (atom-json/atom-reference->json nil :granule with-links)))))))))

(deftest no-links-test
  (is (not (contains? (atom-json/atom-reference->json nil :granule {:atom-links [] :inherited-links []})
                      :links)))
  (is (empty? (xml-links {}))))
