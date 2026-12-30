(ns cmr.reindexer.test.data.es-health-test
  (:require
   [clojure.test :refer [deftest is]]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.es-health :as es-health]))

(deftest ready-test
  (let [yellow {:collections "green" :granules "yellow"}
        red {:collections "green" :granules "red"}]
    (is (not (es-health/ready? yellow)))
    (with-redefs [config/reindexer-allow-yellow-elastic (constantly true)]
      (is (es-health/ready? yellow))
      (is (not (es-health/ready? red))))))
