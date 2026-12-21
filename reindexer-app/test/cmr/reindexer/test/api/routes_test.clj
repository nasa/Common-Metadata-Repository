(ns cmr.reindexer.test.api.routes-test
  (:require
   [cheshire.core :as json]
   [clj-time.core :as t]
   [clojure.test :refer [deftest is testing]]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common.time-keeper :as time-keeper]
   [cmr.common.util :refer [are3]]
   [cmr.metadata-db.data.providers :as providers]
   [cmr.reindexer.api.routes :as routes]
   [cmr.reindexer.services.provider-scan :as provider-scan]
   [cmr.transmit.config :as transmit-config]))

(defn- send-requests
  "Posts each {:query :headers} to the granule reindex endpoint of PROV1 with a system token, on
  2026-12-10. The first run stays active until every request is answered. Returns the :responses,
  as [status body], and the :runs started, as [provider-id params]."
  [& requests]
  (let [runs (atom [])
        finish (promise)
        api (routes/make-api {:relative-root-url "" :active-providers (atom #{})})]
    (with-redefs [time-keeper/now (constantly (t/date-time 2026 12 10))
                  acl-fetcher/get-acls (constantly [])
                  providers/get-provider (fn [_db provider-id] {:provider-id provider-id})
                  provider-scan/reindex-provider (fn [_system _request-id {:keys [provider-id]} params]
                                                   (swap! runs conj [provider-id params])
                                                   (deref finish 10000 nil))]
      (let [responses (doall
                       (for [{:keys [query headers]} requests
                             :let [{:keys [status body]}
                                   (api {:request-method :post
                                         :uri "/reindex/granules/provider/PROV1"
                                         :query-string query
                                         :headers (merge {"authorization" (transmit-config/echo-system-token)}
                                                         headers)})]]
                         [status (json/parse-string body true)]))
            started? #(= (count (filter (comp #{202} first) responses)) (count @runs))]
        (loop [attempts 100]
          (when-not (or (started?) (zero? attempts))
            (Thread/sleep 20)
            (recur (dec attempts))))
        (deliver finish true)
        {:responses responses :runs @runs}))))

(deftest reindex-provider-granules-test
  (testing "starts a run up to now, and refuses another one for the same provider while it is active"
    (let [{:keys [responses runs]} (send-requests {:query "after=2026-12-01T00:00:00Z&max_windows=2"}
                                                  {:query ""})]
      (is (= [202 409] (map first responses)))
      (is (= [["PROV1" {:after "2026-12-01T00:00:00Z"
                        :before "2026-12-10T00:00:00Z"
                        :max-windows 2}]]
             runs))))
  (testing "after can be older than 30 days with the override header"
    (is (= [202] (map first (:responses (send-requests {:query "after=2020-01-01T00:00:00Z"
                                                        :headers {"x-cmr-override-date-limit" "true"}}))))))
  (testing "requires permission"
    (is (= {:responses [[401 {:errors ["You do not have permission to perform that action."]}]]
            :runs []}
           (send-requests {:query "" :headers {"authorization" "user-token"}}))))
  (testing "rejects invalid parameters"
    (are3 [query error]
      (is (= {:responses [[400 {:errors [error]}]] :runs []}
             (send-requests {:query query})))

      "a date in another format"
      "before=2026-12-01"
      "before must be ISO8601 UTC with Z suffix (e.g. 2024-01-01T00:00:00Z)"

      "an after date in the future"
      "after=2026-12-11T00:00:00Z"
      "after must be before the before parameter, which defaults to now"

      "an after date older than 30 days"
      "after=2026-11-09T00:00:00Z"
      "after is more than 30 days in the past; set X-CMR-Override-Date-Limit: true to bypass"

      "a repeated parameter"
      "after=2026-12-01T00:00:00Z&after=2026-12-02T00:00:00Z"
      "after must be given only once")))

(deftest unexpected-error-test
  (testing "returns a JSON body"
    (with-redefs [providers/get-provider (fn [& _] (throw (Exception. "Database unavailable")))]
      (let [{:keys [status body]} ((routes/make-api {:relative-root-url "" :active-providers (atom #{})})
                                   {:request-method :post
                                    :uri "/reindex/granules/provider/PROV1"
                                    :headers {"authorization" (transmit-config/echo-system-token)}})]
        (is (= [500 {:errors ["An Internal Error has occurred."]}]
               [status (json/parse-string body true)]))))))
