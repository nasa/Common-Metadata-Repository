(ns cmr.reindexer.test.data.dynamo-job-store-test
  (:require
   [clojure.test :refer [deftest is]]
   [cmr.reindexer.data.dynamo-job-store :as dynamo-job-store]))

(deftest item-test
  (let [job {:job-id "1" :total-dispatched 5 :providers-requested ["PROV2" "PROV1"] :providers-done #{"PROV2"}}
        item (#'dynamo-job-store/job->item job)]
    (is (= #{"job_id" "total_dispatched" "providers_requested" "providers_done"} (set (keys item))))
    (is (= job (#'dynamo-job-store/item->job item)))))

(deftest update-expressions-test
  (is (= {:update "SET #scan_cursor = :set_scan_cursor ADD #providers_done :add_providers_done REMOVE #ttl"
          :condition "#status IN (:is_status_0, :is_status_1) AND #owner IN (:is_owner_0)"
          :names {"#scan_cursor" "scan_cursor" "#providers_done" "providers_done" "#ttl" "ttl"
                  "#status" "status" "#owner" "owner"}
          :values {":set_scan_cursor" 7 ":add_providers_done" #{"PROV1"}
                   ":is_status_0" "failed" ":is_status_1" "paused" ":is_owner_0" "me"}}
         (#'dynamo-job-store/update-expressions
          (array-map :status (sorted-set "paused" "failed") :owner #{"me"})
          {:set {:scan-cursor 7} :add {:providers-done #{"PROV1"}} :remove [:ttl]}))))
