(ns cmr.reindexer.test.services.throttle-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [cmr.reindexer.services.throttle :as throttle]))

(deftest request-test
  (let [throttle (throttle/create-throttle 600)]
    (testing "a batch goes through at once, and the next one waits until the rate has made up for it"
      (is (= 0 (throttle/request throttle 100 0)))
      (is (= 10000 (throttle/request throttle 100 0)))
      (is (= 4000 (throttle/request throttle 100 6000)))
      (is (= 0 (throttle/request throttle 100 10000))))
    (testing "idle time isn't saved up"
      (is (= 0 (throttle/request throttle 100 500000)))
      (is (= 10000 (throttle/request throttle 100 500000))))
    (testing "a new rate applies to a batch that is already waiting"
      (throttle/set-rate throttle 6000 500000)
      (is (= 1000 (throttle/request throttle 100 500000)))
      (is (= 6000 (throttle/get-rate throttle))))))
