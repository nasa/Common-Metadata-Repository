(ns cmr.common-app.test.api.routes-test
  "Unit tests for the search response common to the applications."
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [cmr.common-app.api.routes :as routes]))

(deftest search-after-header-is-ascii-and-round-trips-test
  ;; In the header, a Latin-1 character reaches the client as a raw byte, and
  ;; sending the value back gets an HTTP 500 response. A character beyond
  ;; Latin-1 reaches the client as a space, and sending the value back returns
  ;; the last result again. So the header must contain only ASCII and still
  ;; decode to the same sort values.
  (doseq [[description search-after]
          [["a title with a Latin-1 character"
            ["biogas aus hofdünger in der schweiz" 0.0 0.0
             "biogas-aus-hofdunger-in-der-schweiz" "1.0" 2789814620 11]]
           ["a title with characters outside Latin-1"
            ["東京の気温" 0.0 0.0 "tokyo-temperature" "1.0" 1200000000 1]]]]
    (testing description
      (let [header (get-in (routes/search-response {:results ""
                                                    :result-format :json
                                                    :search-after search-after})
                           [:headers routes/SEARCH_AFTER_HEADER])]
        (is (re-matches #"\p{ASCII}*" header))
        (is (= search-after (json/decode header)))))))
