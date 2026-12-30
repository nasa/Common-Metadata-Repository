(ns cmr.elastic-utils.test.es-helper
  "Tests for the cmr.elastic-utils.es-helper namespace"
  (:require
   [clj-http.client :as http]
   [clojure.test :refer [deftest is testing]]
   [cmr.elastic-utils.es-helper :as es-helper]))

(deftest bulk-test
  (let [bulk (fn [response]
               (with-redefs [http/post (constantly response)]
                 (es-helper/bulk {:uri "http://localhost:9200"} [{:index {:_id "G1-PROV1"}} {}])))]
    (testing "returns the decoded body"
      (is (= {:errors false :items []}
             (bulk {:status 200 :body "{\"errors\":false,\"items\":[]}"}))))
    (testing "returns the status and body when the request fails, even if the body isn't JSON"
      (is (= {:status 413 :error ""}
             (bulk {:status 413 :body ""}))))))
