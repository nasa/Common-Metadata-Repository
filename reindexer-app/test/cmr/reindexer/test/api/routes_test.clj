(ns cmr.reindexer.test.api.routes-test
  (:require
   [cheshire.core :as json]
   [clj-time.core :as t]
   [clojure.test :refer [deftest is testing]]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.common.util :refer [are3]]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.api.routes :as routes]
   [cmr.reindexer.data.es-health :as es-health]
   [cmr.reindexer.data.job-store :as job-store]
   [cmr.reindexer.data.memory-job-store :as memory-job-store]
   [cmr.reindexer.services.concept-indexer :as concept-indexer]
   [cmr.reindexer.services.job-runner :as job-runner]
   [cmr.reindexer.services.throttle :as throttle]
   [cmr.transmit.config :as transmit-config])
  (:import
   (java.io ByteArrayInputStream)))

(def ^:private providers
  [{:provider-id "PROV2"} {:provider-id "PROV1"} {:provider-id "SMALL" :small true}])

(defn- create-system
  []
  {:relative-root-url ""
   :job-store (memory-job-store/create-job-store)
   :throttle (throttle/create-throttle 1000)
   :running-jobs (atom {})
   ;; Ids of the jobs that would have been run
   :started-jobs (atom [])})

(defn- send-request
  "Sends a request on 2026-12-10, with a system token unless headers are given, and without running the
  job it starts. Returns the status and body."
  [system method uri & [{:keys [query headers body]}]]
  (with-redefs [time-keeper/now (constantly (t/date-time 2026 12 10))
                acl-fetcher/get-acls (constantly [])
                providers/get-providers (constantly providers)
                providers/get-provider (fn [_db provider-id]
                                         (first (filter #(= provider-id (:provider-id %)) providers)))
                es-health/get-health (constantly {:collections "green" :granules "green"})
                job-runner/start-job (fn [{:keys [started-jobs]} job]
                                       (swap! started-jobs conj (:job-id job)))]
    (let [{:keys [status body]} ((routes/make-api system)
                                 {:request-method method
                                  :uri uri
                                  :query-string query
                                  :headers (or headers
                                               {"authorization" (transmit-config/echo-system-token)})
                                  :body (ByteArrayInputStream. (.getBytes (str body)))})]
      [status (json/parse-string body true)])))

(deftest start-job-test
  (are3 [uri request expected-job]
    (let [system (create-system)
          [status {:keys [request_id]}] (send-request system :post uri request)]
      (is (= 202 status))
      (is (= [request_id] @(:started-jobs system)))
      (is (= (merge {:status "running" :before "2026-12-10T00:00:00Z"} expected-job)
             (select-keys (job-store/get-job (:job-store system) request_id)
                          [:status :concept-type :providers-requested :collection-id :after :before
                           :source-url]))))

    "all granules, without the small providers"
    "/reindex/granules" {}
    {:concept-type "granules"
     :providers-requested ["PROV1" "PROV2"]
     :source-url "/reindex/granules"}

    "a provider's granules, from a date older than 30 days"
    "/reindex/granules/provider/PROV1" {:query "after=2020-01-01T00:00:00Z"
                                        :headers {"authorization" (transmit-config/echo-system-token)
                                                  "x-cmr-override-date-limit" "true"}}
    {:concept-type "granules-by-provider"
     :providers-requested ["PROV1"]
     :after "2020-01-01T00:00:00Z"
     :source-url "/reindex/granules/provider/PROV1?after=2020-01-01T00:00:00Z"}

    "a token in the URL, which isn't kept"
    "/reindex/granules/provider/PROV1" {:query (format "token=%s&before=2026-12-01T00:00:00Z"
                                                       (transmit-config/echo-system-token))
                                        :headers {}}
    {:concept-type "granules-by-provider"
     :providers-requested ["PROV1"]
     :before "2026-12-01T00:00:00Z"
     :source-url "/reindex/granules/provider/PROV1?token=XXX&before=2026-12-01T00:00:00Z"}

    "several providers' granules, in the order given"
    "/reindex/granules/providers" {:body "{\"provider_ids\": [\"PROV2\", \"PROV1\", \"PROV2\"]}"}
    {:concept-type "granules-by-providers"
     :providers-requested ["PROV2" "PROV1"]
     :source-url "/reindex/granules/providers"}

    "a collection's granules"
    "/reindex/granules/collection/C1-PROV1" {}
    {:concept-type "granules-by-collection"
     :collection-id "C1-PROV1"
     :source-url "/reindex/granules/collection/C1-PROV1"}

    "collections, provider by provider"
    "/reindex/collections" {}
    {:concept-type "collections"
     :providers-requested ["PROV1" "PROV2" "SMALL"]
     :source-url "/reindex/collections"}

    "another concept type"
    "/reindex/citations" {}
    {:concept-type "citations"
     :source-url "/reindex/citations"}))

(deftest rejected-job-test
  (are3 [uri request expected-response]
    (let [system (create-system)
          [status error] expected-response]
      (is (= [status {:errors [error]}] (send-request system :post uri request)))
      (is (empty? (job-store/find-jobs (:job-store system) nil nil))))

    "a token without permission"
    "/reindex/granules" {:headers {"authorization" "user-token"}}
    [401 "You do not have permission to perform that action."]

    "a date in another format"
    "/reindex/granules" {:query "before=2026-12-01"}
    [400 "before must be ISO8601 UTC with Z suffix (e.g. 2024-01-01T00:00:00Z)"]

    "an after date in the future"
    "/reindex/granules" {:query "after=2026-12-11T00:00:00Z"}
    [400 "after must be before the before parameter, which defaults to now"]

    "an after date older than 30 days"
    "/reindex/granules" {:query "after=2026-11-09T00:00:00Z"}
    [400 "after is more than 30 days in the past; set X-CMR-Override-Date-Limit: true to bypass"]

    "a repeated parameter"
    "/reindex/granules" {:query "after=2026-12-01T00:00:00Z&after=2026-12-02T00:00:00Z"}
    [400 "after must be given only once"]

    "an unknown provider"
    "/reindex/granules/providers" {:body "{\"provider_ids\": [\"PROV1\", \"PROV9\"]}"}
    [400 "Unknown provider ID: PROV9"]

    "a small provider's collection"
    "/reindex/granules/collection/C1-SMALL" {}
    [400 "Granule reindexing is disabled for small provider SMALL"]

    "a collection id that isn't safe to put in the SQL"
    "/reindex/granules/collection/C1-PROV1'x" {}
    [400 "Invalid collection ID format: C1-PROV1'x"]

    "a concept id with too long a number"
    "/reindex/concept/C9999999999999999999-PROV1" {}
    [400 "Invalid concept ID format: C9999999999999999999-PROV1"]

    "a body that isn't JSON"
    "/reindex/granules/providers" {:body "PROV1"}
    [400 "The request body must be a JSON object"]

    "an unknown concept type"
    "/reindex/granule" {}
    [404 "Unknown concept type: granule"]))

(deftest reindex-concept-test
  (let [reindex (fn [{:keys [concept-id] :as concept}]
                  (let [system (create-system)
                        indexed (atom [])]
                    (with-redefs [concepts/get-latest-concepts (constantly [concept])
                                  concept-indexer/with-fresh-caches (fn [system _concept-type] system)
                                  index-service/index-concept-by-concept-id-revision-id
                                  (fn [_context concept-id revision-id _options]
                                    (swap! indexed conj [concept-id revision-id]))]
                      {:status (first (send-request system :post (str "/reindex/concept/" concept-id)))
                       :indexed @indexed
                       :jobs (map (juxt :status :total-dispatched)
                                  (job-store/find-jobs (:job-store system) nil nil))})))]
    (is (= {:status 202 :indexed [["C1-PROV1" 3]] :jobs [["completed" 1]]}
           (reindex {:concept-id "C1-PROV1" :revision-id 3})))
    (testing "a subscription of the CMR provider, which isn't in the providers table"
      (is (= {:status 202 :indexed [["SUB1-CMR" 1]] :jobs [["completed" 1]]}
             (reindex {:concept-id "SUB1-CMR" :revision-id 1}))))
    (testing "a type that has no index isn't found"
      (is (= {:status 404 :indexed [] :jobs []}
             (reindex {:concept-id "AG1-PROV1" :revision-id 1}))))
    (testing "a deleted concept isn't found"
      (is (= {:status 404 :indexed [] :jobs []}
             (reindex {:concept-id "C1-PROV1" :revision-id 3 :deleted true}))))))

(deftest job-control-test
  (let [system (create-system)
        [_ {job-id :request_id}] (send-request system :post "/reindex/granules/provider/PROV1")
        job-uri (str "/jobs/" job-id)]
    (testing "a second run of the same provider is refused"
      (is (= [409 {:errors [(format "Job %s is already reindexing PROV1" job-id)]}]
             (send-request system :post "/reindex/granules/provider/PROV1"))))
    (testing "pausing and resuming"
      (is (= [200 {:job_id job-id :status "paused"}] (send-request system :post (str job-uri "/pause"))))
      (is (= [202 {:job_id job-id :status "running"}] (send-request system :post (str job-uri "/resume"))))
      (is (= [job-id job-id] @(:started-jobs system))))
    (testing "listing and reading jobs needs no token"
      (let [[status {:keys [jobs count]}] (send-request system :get "/jobs" {:query "status=running"
                                                                             :headers {}})]
        (is (= [200 1 job-id] [status count (:job_id (first jobs))])))
      (is (= {:job_id job-id :lease_lapsed false :providers_remaining ["PROV1"]}
             (select-keys (second (send-request system :get job-uri {:headers {}}))
                          [:job_id :lease_lapsed :providers_remaining]))))
    (testing "changing one does"
      (doseq [[method uri] [[:delete job-uri] [:post (str job-uri "/pause")] [:post (str job-uri "/resume")]
                            [:put "/throttle"]]]
        (is (= 401 (first (send-request system method uri {:headers {"authorization" "user-token"}}))))))
    (testing "cancelling, which can't be undone"
      (is (= [200 {:job_id job-id :status "cancelled"}] (send-request system :delete job-uri)))
      (is (= 409 (first (send-request system :post (str job-uri "/resume"))))))
    (is (= 404 (first (send-request system :get "/jobs/missing"))))))

(deftest throttle-test
  (let [system (create-system)]
    (is (= [400 {:errors ["rate_per_minute must be a positive integer"]}]
           (send-request system :put "/throttle" {:body "{\"rate_per_minute\": 0}"})))
    (is (= [200 {:rate_per_minute 300}]
           (send-request system :put "/throttle" {:body "{\"rate_per_minute\": 300}"})))
    (is (= [200 {:rate_per_minute 300}] (send-request system :get "/throttle")))
    (is (= 300 (get-in (send-request system :get "/status") [1 :task :rate_limit_per_minute])))))

(deftest unexpected-error-test
  (testing "returns a JSON body"
    (with-redefs [throttle/get-rate (fn [_] (throw (Exception. "Unexpected")))]
      (is (= [500 {:errors ["An Internal Error has occurred."]}]
             (send-request (create-system) :get "/throttle"))))))
