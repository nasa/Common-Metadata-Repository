(ns cmr.reindexer.test.data.es-health-test
  (:require
   [clojure.test :refer [deftest is]]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.es-health :as es-health]))

(deftest allow-yellow-test
  (with-redefs [config/reindexer-allow-yellow-elastic (constantly true)]
    (is (es-health/ready? {:collections "green" :granules "yellow"}))
    (is (not (es-health/ready? {:collections "green" :granules "red"})))))
