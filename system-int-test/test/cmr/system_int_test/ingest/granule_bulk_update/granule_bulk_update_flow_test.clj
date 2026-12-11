(ns cmr.system-int-test.ingest.granule-bulk-update.granule-bulk-update-flow-test
  "CMR granule bulk update work flow integration tests."
  (:require
   [cheshire.core :as json]
   [clojure.test :refer :all]
   [clojure.string :as string]
   [cmr.common.util :as util :refer [are3]]
   [cmr.common-app.test.side-api :as side]
   [cmr.ingest.config :as ingest-config]
   [cmr.message-queue.test.queue-broker-side-api :as qb-side-api]
   [cmr.system-int-test.utils.dev-system-util :as dev-sys-util]
   [cmr.mock-echo.client.echo-util :as e]
   [cmr.system-int-test.data2.core :as data-core]
   [cmr.system-int-test.data2.granule :as granule]
   [cmr.system-int-test.data2.umm-spec-collection :as data-umm-c]
   [cmr.system-int-test.system :as s]
   [cmr.system-int-test.utils.ingest-util :as ingest]))

(use-fixtures :each (ingest/reset-fixture {"provguid1" "PROV1"
                                           "provguid2" "PROV2"}))

(defn- task-names
  [provider-id]
  (map :name (:tasks (ingest/granule-bulk-update-tasks provider-id))))

(defn- wait-for-task-names-without
  "Polls the provider's granule bulk update task names until none starts with prefix, for up to
  30 seconds, and returns the last names seen."
  [provider-id prefix]
  (loop [tries 60]
    (let [names (task-names provider-id)]
      (if (or (zero? tries) (not-any? #(string/starts-with? % prefix) names))
        names
        (do
          (Thread/sleep 500)
          (recur (dec tries)))))))

(deftest granule-bulk-update-workflow-test
  (let [bulk-update-options {:token (e/login (s/context) "user1")}
        ;; collection on PROV1
        coll1 (data-core/ingest-umm-spec-collection
               "PROV1" (data-umm-c/collection {:EntryTitle "coll1"
                                               :ShortName "short1"
                                               :Version "V1"
                                               :native-id "native1"}))
        coll2 (data-core/ingest-umm-spec-collection
               "PROV1" (data-umm-c/collection {:EntryTitle "coll2"
                                               :ShortName "short2"
                                               :Version "V2"
                                               :native-id "native2"}))
        gran1 (ingest/ingest-concept
               (data-core/item->concept
                (granule/granule-with-umm-spec-collection
                 coll1
                 (:concept-id coll1)
                 {:native-id "gran-native1-1"
                  :granule-ur "SC:AE_5DSno.002:30500511"})))
        gran2 (ingest/ingest-concept
               (data-core/item->concept
                (granule/granule-with-umm-spec-collection
                 coll1
                 (:concept-id coll1)
                 {:native-id "gran-native1-2"
                  :granule-ur "SC:AE_5DSno.002:30500512"})))
        gran3 (ingest/ingest-concept
               (data-core/item->concept
                (granule/granule-with-umm-spec-collection
                 coll2
                 (:concept-id coll2)
                 {:native-id "gran-native2-3"
                  :granule-ur "SC:coll2:30500513"})))
        ;; collection on PROV2
        coll3 (data-core/ingest-umm-spec-collection
               "PROV2" (data-umm-c/collection {:EntryTitle "coll3"
                                               :ShortName "short3"
                                               :Version "V3"
                                               :native-id "native3"}))
        ;; granule on PROV2
        gran4 (ingest/ingest-concept
               (data-core/item->concept
                (granule/granule-with-umm-spec-collection
                 coll3
                 (:concept-id coll3)
                 {:provider-id "PROV2"
                  :native-id "gran-native3-4"
                  :granule-ur "SC:coll3:30500514"})))]

    (testing "Granule bulk update response in xml/json format"
      (let [update1 {:name "add opendap links"
                     :operation "UPDATE_FIELD"
                     :update-field "OPeNDAPLink"
                     :updates [["SC:AE_5DSno.002:30500511" "https://url30500511"]
                               ["SC:AE_5DSno.002:30500512" "https://url30500512"]]}
            update1-json (json/generate-string update1)
            ;; intentionally made the following call verbose to make sure we are parsing xml
            update1-response (ingest/parse-bulk-update-body
                              :xml
                              (ingest/bulk-update-granules
                               "PROV1"
                               update1
                               (assoc bulk-update-options :accept-format :xml :raw? true)))
            task1-id (:task-id update1-response)
            update2 {:name "add opendap links"
                     :operation "UPDATE_FIELD"
                     :update-field "OPeNDAPLink"
                     :updates [["SC:AE_5DSno.002:30500511" "https://url30500511"]
                               ["SC:coll2:30500513" "https://url30500513"]]}
            update2-json (json/generate-string update2)
            ;; intentionally made the following call verbose to make sure we are parsing JSON
            update2-response (ingest/parse-bulk-update-body
                              :json
                              (ingest/bulk-update-granules
                               "PROV1"
                               update2
                               (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-id (str (:task-id update2-response))
            ;; add a 9 more bulk update to test the sorting of the task-ids, in desc order, as numbers, not alphabetically.
            update2-1-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-1-id (str (:task-id update2-1-response))
            update2-2-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-2-id (str (:task-id update2-2-response))
            update2-3-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-3-id (str (:task-id update2-3-response))
            update2-4-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-4-id (str (:task-id update2-4-response))
            update2-5-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-5-id (str (:task-id update2-5-response))
            update2-6-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-6-id (str (:task-id update2-6-response))
            update2-7-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-7-id (str (:task-id update2-7-response))
            update2-8-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-8-id (str (:task-id update2-8-response))
            update2-9-response (ingest/parse-bulk-update-body
                                :json
                                (ingest/bulk-update-granules
                                 "PROV1"
                                 update2
                                 (assoc bulk-update-options :accept-format :json :raw? true)))
            task2-9-id (str (:task-id update2-9-response))

            ;; run granule bulk update on PROV2 to verify get task status works for given provider
            update3 {:operation "UPDATE_FIELD"
                     :update-field "OPeNDAPLink"
                     :updates [["SC:coll3:30500514" "https://url30500514"]
                               ["SC:non-existent" "https://url30500515"]]}
            update3-json (json/generate-string update3)
            update3-response (ingest/bulk-update-granules "PROV2" update3 bulk-update-options)
            task3-id (str (:task-id update3-response))]
        (qb-side-api/wait-for-terminal-states)

        ;; verify granule bulk update status can be retrieved successfully
        ;; which implies the responses are returned in the desired formats
        (is (= 200 (:status update1-response)))
        (is (= 200 (:status update2-response)))
        (is (= 200 (:status update3-response)))

        (ingest/update-granule-bulk-update-task-statuses)

        (testing "Granule bulk update tasks response sorting on task-id in desc order as numbers"
          (let [response (ingest/granule-bulk-update-tasks
                          "PROV1"
                          {:accept-format :json})
                {:keys [status tasks]} response]
            (is (= 200 status))
            (is (= ["11" "10" "9" "8" "7" "6" "5" "4" "3" "2" "1"]
                   (map :task-id tasks)))))
        (testing "Granule bulk update tasks response sorting on task-id in desc order as numbers when max rows returned is less than the total rows"
          (side/eval-form `(ingest-config/set-granule-bulk-update-tasks-max-rows! 5))
          (let [response (ingest/granule-bulk-update-tasks
                          "PROV1"
                          {:accept-format :json})
                {:keys [status tasks]} response]
            (is (= 200 status))
            ;; make sure latest task-ids are returned when the max-rows are applied.
            (is (= ["11" "10" "9" "8" "7"]
                   (map :task-id tasks))))
          (side/eval-form `(ingest-config/set-granule-bulk-update-tasks-max-rows! 1000)))
        (testing "Granule bulk update tasks response sorting on task-id in desc order as numbers when date is passed in the query"
          (let [response1 (ingest/granule-bulk-update-tasks
                          "PROV1"
                          {:accept-format :json}
                          "2000-01-01T10:00:00Z")
                response2 (ingest/granule-bulk-update-tasks
                          "PROV1"
                          {:accept-format :json}
                          "2050-01-01T10:00:00Z")
                response3 (ingest/granule-bulk-update-tasks
                          "PROV1"
                          {:accept-format :json}
                          "2000-01-01T10:00:00Z,2050-01-01T10:00:00Z")]
            (is (= 200 (:status response1)))
            (is (= ["11" "10" "9" "8" "7" "6" "5" "4" "3" "2" "1"]
                   (map :task-id (:tasks response1))))
            (is (= 200 (:status response2)))
            (is (= [] 
                   (map :task-id (:tasks response2))))
            (is (= 200 (:status response3)))
            (is (= ["11" "10" "9" "8" "7" "6" "5" "4" "3" "2" "1"]
                   (map :task-id (:tasks response3))))))
        (testing "Granule bulk update tasks response"
          ;; PROV1
          (are3 [accept-format]
            (let [response (ingest/granule-bulk-update-tasks
                            "PROV1"
                            {:accept-format accept-format})
                  {:keys [status tasks]} response]
              (is (= 200 status))
              (is (= (set [{:task-id task1-id,
                            :name (str "add opendap links: " task1-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update1-json}
                           {:task-id task2-id,
                            :name (str "add opendap links: " task2-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-1-id,
                            :name (str "add opendap links: " task2-1-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-2-id,
                            :name (str "add opendap links: " task2-2-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-3-id,
                            :name (str "add opendap links: " task2-3-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-4-id,
                            :name (str "add opendap links: " task2-4-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-5-id,
                            :name (str "add opendap links: " task2-5-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-6-id,
                            :name (str "add opendap links: " task2-6-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-7-id,
                            :name (str "add opendap links: " task2-7-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-8-id,
                            :name (str "add opendap links: " task2-8-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}
                           {:task-id task2-9-id,
                            :name (str "add opendap links: " task2-9-id)
                            :status-message "All granule updates completed successfully.",
                            :status "COMPLETE",
                            :request-json-body update2-json}])
                     (set (map #(dissoc % :created-at) tasks)))))
            "JSON" :json
            "XML" :xml)

          ;; PROV2, also with failing granule
          (are3 [accept-format]
            (let [response (ingest/granule-bulk-update-tasks
                            "PROV2"
                            {:accept-format accept-format})
                  {:keys [status tasks]} response]
              (is (= 200 status))
              (is (= (set [{:task-id task3-id,
                            :name (str task3-id ": " task3-id)
                            :status-message "Task completed with 1 FAILED and 1 UPDATED out of 2 total granule update(s).",
                            :status "COMPLETE",
                            :request-json-body update3-json}])
                     (set (map #(dissoc % :created-at) tasks)))))
            "JSON" :json
            "XML" :xml)

          (testing "Granule bulk update tasks invalid format"
            (let [{:keys [status errors]} (ingest/granule-bulk-update-tasks
                                           "PROV1"
                                           {:accept-format :umm-json})]
              (is (= 400 status))
              (is (= ["The mime types specified in the accept header [application/umm-json] are not supported."]
                     errors))))

          (testing "Granule bulk update tasks non-existent provider"
            (let [{:keys [status errors]} (ingest/granule-bulk-update-tasks "PROVX")]
              (is (= 422 status))
              (is (= ["Provider with provider-id [PROVX] does not exist."]
                     errors)))))

        (testing "Granule bulk update task status response"
          (let [task3-expected {:status 200,
                                :name (str task3-id ": " task3-id)
                                :task-status "COMPLETE"
                                :status-message "Task completed with 1 FAILED and 1 UPDATED out of 2 total granule update(s).",
                                :request-json-body update3-json
                                :granule-statuses
                                [{:granule-ur "SC:coll3:30500514"
                                  :status "UPDATED"}
                                 {:granule-ur "SC:non-existent"
                                  :status "FAILED"
                                  :status-message (format "Granule UR [SC:non-existent] in task-id [%s] does not exist."
                                                          task3-id)}]}]
            (testing "default result format"
              (let [status-req-options {:query-params {:show_granules "true" :show_request "true"}}
                    response (ingest/granule-bulk-update-task-status task3-id status-req-options)]
                (is (= task3-expected
                       (dissoc response :created-at)))))

            (testing "JSON result format"
              (let [status-req-options {:query-params {:show_granules "true" :show_request "true"}
                                        :accept-format :json}
                    response (ingest/granule-bulk-update-task-status task3-id status-req-options)]
                (is (= task3-expected
                       (dissoc response :created-at)))))

            (testing "xml result format"
              (let [{:keys [status errors]} (ingest/granule-bulk-update-task-status
                                             task3-id {:accept-format :xml})]
                (is (= 400 status))
                (is (= ["Granule bulk update task status is only supported in JSON format."]
                       errors))))

            (testing "non-existent task id"
              (let [{:keys [status errors]} (ingest/granule-bulk-update-task-status 12345)]
                (is (= 404 status))
                (is (= ["Granule bulk update task with task id [12345] could not be found."]
                       errors))))))))
    (testing "Granule bulk cleanup job deletes old tasks"
      (s/only-with-real-database
        (let [bulk-update-options {:token (e/login (s/context) "user1")}
              update1 {:name "an old update"
                       :operation "UPDATE_FIELD"
                       :update-field "OPeNDAPLink"
                       :updates [["SC:AE_5DSno.002:30500511" "https://A-LONG-TIME-AGO"]
                                 ["SC:AE_5DSno.002:30500512" "https://IN-A-GALAXY-FAR-FAR-AWAY"]]}
              update2 {:name "a much newer update"
                       :operation "UPDATE_FIELD"
                       :update-field "OPeNDAPLink"
                       :updates [["SC:coll2:30500513" "https://please-do-not-delete-me"]]}
              ;; Intentionally verbose to make sure we are parsing xml.
              bulk-update! (fn [update]
                             (ingest/parse-bulk-update-body
                              :xml
                              (ingest/bulk-update-granules
                               "PROV1"
                               update
                               (assoc bulk-update-options :accept-format :xml :raw? true))))
              batch-size (dev-sys-util/eval-in-dev-sys
                          `(ingest-config/granule-bulk-cleanup-batch-size))
              ;; Freeze time so the first task is past the retention period.
              old-task (do
                         (dev-sys-util/freeze-time! "2019-01-01T10:00:00Z")
                         (try
                           (bulk-update! update1)
                           (finally
                             (dev-sys-util/clear-current-time!))))]
          (is (= 200 (:status old-task)))
          (is (= 200 (:status (bulk-update! update2))))
          (qb-side-api/wait-for-terminal-states)
          ;; The status poll skips tasks past the incomplete age, so widen it to complete the old task.
          (let [incomplete-age (dev-sys-util/eval-in-dev-sys
                                `(ingest-config/granule-bulk-cleanup-incomplete-minimum-age))]
            (dev-sys-util/eval-in-dev-sys
             `(ingest-config/set-granule-bulk-cleanup-incomplete-minimum-age! 100000))
            (try
              (ingest/update-granule-bulk-update-task-statuses)
              (finally
                (dev-sys-util/eval-in-dev-sys
                 `(ingest-config/set-granule-bulk-cleanup-incomplete-minimum-age! ~incomplete-age)))))
          (is (= "COMPLETE"
                 (:task-status (ingest/granule-bulk-update-task-status (:task-id old-task)))))
          ;; Batch size 1 runs the batch delete several times on Oracle; unit tests check batching.
          (dev-sys-util/eval-in-dev-sys
           `(ingest-config/set-granule-bulk-cleanup-batch-size! 1))
          (try
            (ingest/cleanup-bulk-granule-update-tasks)
            (let [names (wait-for-task-names-without "PROV1" "an old update")]
              (is (not-any? #(string/starts-with? % "an old update") names))
              (is (some #(string/starts-with? % "a much newer update") names)))
            (is (= 404 (:status (ingest/granule-bulk-update-task-status (:task-id old-task)))))
            (finally
              (dev-sys-util/eval-in-dev-sys
               `(ingest-config/set-granule-bulk-cleanup-batch-size! ~batch-size)))))))))
