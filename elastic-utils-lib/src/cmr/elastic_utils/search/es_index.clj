(ns cmr.elastic-utils.search.es-index
  "Implements searching against Elasticsearch. Defines an Elastic Search Index component."
  (:require
   [cheshire.core :as json]
   [clojure.set :as set]
   [clojure.string :as string]
   [cmr.common.concepts :as concepts]
   [cmr.common.lifecycle :as lifecycle]
   [cmr.common.log :refer [debug info warnf]]
   [cmr.common.services.errors :as errors]
   [cmr.common.services.search.query-model :as qm]
   [cmr.common.util :as util]
   [cmr.elastic-utils.config :as es-config]
   [cmr.elastic-utils.connect :as es]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.es-index-helper :as esi-helper]
   [cmr.elastic-utils.search.es-query-to-elastic :as q2e]
   [cmr.transmit.connection :as transmit-conn])
  (:import
   clojure.lang.ExceptionInfo
   java.net.UnknownHostException
   (cmr.common.services.search.query_model ConditionGroup MatchAllCondition MatchNoneCondition
                                           StringCondition StringsCondition)))

(def empty-es-results
  "An empty result returned by Elasticsearch when no match is found."
  {:took 0, :timed_out false, :_shards {:total 0, :successful 0, :skipped 0, :failed 0}, :hits {:total {:value 0}, :max_score nil, :hits ()}})

(defmulti concept-type->index-info
  "Returns index info based on input concept type. The map should contain a :type-name key along
   with an :index-name key.
   :index-name can refer to a single index or a comma separated string of
   multiple index names.
   All index name strings in index-name are expected to be the same type as :type-name."
  (fn [_context concept-type _query]
    concept-type))

(defmethod concept-type->index-info :collection
  [_context _ query]
  {:index-name (if (:all-revisions? query)
                 (esi-helper/index-alias "1_all_collection_revisions")
                 (es-config/collections-index-alias))
   :type-name "collection"})

(defmulti concept-type+result-format->fields
  "Returns the fields that should be selected out of elastic search given a concept type and result
   format"
  (fn [concept-type query]
    [concept-type (qm/base-result-format query)]))

(defmethod concept-type+result-format->fields [:granule :xml]
  [_concept-type _query]
  ["granule-ur"
   "provider-id"
   "concept-id"])

(defmethod concept-type+result-format->fields [:collection :xml]
  [_concept-type _query]
  ["entry-title"
   "provider-id"
   "short-name"
   "version-id"
   "concept-id"
   "deleted"
   "revision-id"
   "_score"])

(defn context->search-index
  "Returns the search index given a context. This assumes that the search index is always located
   in a system using the :search-index key."
  [context es-cluster-name]
  (cond
    (= es-cluster-name es-config/elastic-name) (get-in context [:system :search-index])
    (= es-cluster-name es-config/gran-elastic-name) (get-in context [:system :gran-search-index])
    :else (throw (Exception. (es-config/invalid-elastic-cluster-name-msg es-cluster-name)))))

(defn context->conn
  "Returns the connection given a context. This assumes that the search index is always located in
   a system using the :search-index key."
  [context es-cluster-name]
  (:conn (context->search-index context es-cluster-name)))

(defn- ensure-sort-keys-for-search-after
  "Ensures sort-keys include _id for search_after"
  [sort-keys]
  (if (some #(= (:field %) "_id") sort-keys)
    sort-keys
    (conj (vec sort-keys) {:field "_id" :order :asc})))

(defn- extract-search-after-values
  "Extracts the sort values from the last hit for use in search_after"
  [hits]
  (when-let [last-hit (last hits)]
    (:sort last-hit)))

(defn- query-fields->elastic-fields
  "Converts all of the CMR business logic field names to the actual fields in elastic."
  [concept-type fields]
  (map #(q2e/query-field->elastic-field (keyword %) concept-type) fields))

(defn- query->execution-params
  "Returns the Elasticsearch execution parameters extracted from the query. These are the
  actual ES parameters as expected by the elastisch library. The :scroll-id parameter is special
  and is stripped out before calling elastisch to determine whether a normal search call or a
  scroll call should be made."
  [query]
  (let [{:keys [page-size
                offset
                concept-type
                aggregations
                highlights
                scroll
                scroll-id
                search-after
                remove-source]} query
        sort-params (q2e/query->sort-params query)
        scroll-timeout (when scroll (es-config/elastic-scroll-timeout))
        search-type (if scroll
                      (es-config/elastic-scroll-search-type)
                      "query_then_fetch")
        fields (query-fields->elastic-fields
                concept-type
                (or (:result-fields query)
                    (concept-type+result-format->fields concept-type query)))]
    {:version true
     :timeout (es-config/elastic-query-timeout)
     :sort sort-params
     :size page-size
     :from offset
     :_source (if (nil? remove-source) fields false)
     :aggs aggregations
     :scroll scroll-timeout
     :scroll-id scroll-id
     :search-after search-after
     :search_type search-type
     :highlight highlights}))

(defmulti handle-es-exception
  "Handles exceptions from ES. Unexpected exceptions are simply re-thrown."
  (fn [ex _scroll-id]
    (:status (ex-data ex))))

(defmethod handle-es-exception 404
  [ex scroll-id]
  (if scroll-id
    (errors/throw-service-error :not-found (format "Scroll session [%s] does not exist" scroll-id))
    (throw ex)))

(defmethod handle-es-exception :default
  [ex _scroll-id]
  (throw ex))

(defn- scroll-search
  "Performs a scroll search, handling errors where possible."
  [context scroll-id es-cluster-name]
  (try
    (es-helper/scroll
     (context->conn context es-cluster-name)
     scroll-id
     {:scroll (es-config/elastic-scroll-timeout)})
    (catch ExceptionInfo e
      (handle-es-exception e scroll-id))))

(defn get-es-cluster-name-from-concept-id
  "Given a singular concept-id, we determine which elastic cluster it belongs in."
  [concept-id]
    (if (= :granule (concepts/concept-id->type concept-id))
      es-config/gran-elastic-name
      es-config/elastic-name))

(defn get-es-cluster-name-from-index-info
  [index-info]
  (if (= (:type-name index-info) "granule")
    es-config/gran-elastic-name
    es-config/elastic-name))

(defn- do-send-with-retry
  "Sends a query to ES, either normal or using a scroll query."
  [context index-info query max-retries]
  (try
    (if (pos? max-retries)
      (if-let [scroll-id (:scroll-id query)]
        (scroll-search context scroll-id (get-es-cluster-name-from-index-info index-info))
        (es-helper/search
          (context->conn context (get-es-cluster-name-from-index-info index-info))
          (:index-name index-info)
          [(:type-name index-info)]
          query))
      (errors/throw-service-error :service-unavailable "Exhausted retries to execute ES query"))

    (catch UnknownHostException _e
      (warnf (str "Execute ES query failed because of UnknownHostException. Retry in %.3f seconds. "
                  "Will retry up to %d times. No more then %d tries can be made.")
             (/ (es-config/elastic-unknown-host-retry-interval-ms) 1000.0)
             max-retries
             (es-config/elastic-unknown-host-retries))
      (Thread/sleep (es-config/elastic-unknown-host-retry-interval-ms))
      (do-send-with-retry context index-info query (dec max-retries)))

    (catch clojure.lang.ExceptionInfo e
      (when-let [body (:body (ex-data e))]

        (warnf "Execute ES query in do-send-with-retry failed with message '%s' and body «%s»"
               (.getMessage e)
               (util/trunc body 1024))

        (when (re-find #"Trying to create too many scroll contexts" body)
          (errors/throw-service-error
           :too-many-requests
           "CMR is currently experiencing too many scroll searches to complete this request.
            Scroll is deprecated in CMR. Please consider switching your scroll requests to use
            search-after. See
            https://cmr.earthdata.nasa.gov/search/site/docs/search/api.html#search-after.
            This will make your workflow simpler (no more clear-scroll calls) and improve the
            stability of both your searches and CMR. Thank you!"))

        (when (re-find #"Trying to create too many buckets" body)
          (errors/throw-service-error
           :payload-too-large
           "The search is creating more buckets than allowed by CMR. Please narrow your search."))

        (when (and (= 400 (:status (ex-data e)))
                   (re-find #"(?i)(?:maxClauseCount is set to [0-9]+|too many clauses)" body))
          (errors/throw-service-error
           :payload-too-large
           "The search is creating more clauses than allowed by CMR. Please narrow your search."))

        (when (re-find #"Cannot normalize a vector length 0" body)
          (errors/throw-service-error
           :bad-request
           "The search shapefile points are too close together and have too much precision. Please
            reduce precision or simplify your shapefile."))

        (let [status (:status (ex-data e))]
          (when (some #{status} [400 422])
            (let [body-map (try
                             (json/parse-string body true)
                             (catch Exception _
                               nil))
                  err-reason (or (some-> body-map :error :root_cause)
                                 (get-in body-map [:error :reason])
                                 body)
                  ;; Only add the hint if search-after was involved
                  is-search-after? (or (:search-after query)
                                       (:search_after query)
                                       (re-find #"search_after" body)
                                       (re-find #"search-after" body))
                  full-msg (if is-search-after?
                             (format "The search failed with error: %s. Please double check your search_after header." (str err-reason))
                             (format "Elasticsearch reported a bad request error: %s" (str err-reason)))]
              (errors/throw-service-error :bad-request full-msg))))

        (throw (ex-info "An unhandled exception occurred" {} e)))
      ;; for other errors, rethrow the exception
      (throw e))))

(defn- do-send
  "Sends a query to ES, either normal or using a scroll query."
  [context index-info query]
  (do-send-with-retry context index-info query (es-config/elastic-unknown-host-retries)))

(defn- send-query
  "Send the query to ES using either a normal query or a scroll query. Handle socket exceptions
  by retrying."
  [context index-info query]
  (transmit-conn/handle-socket-exception-retries
   (do-send context index-info query)))

(defn- add-shard-count-to-context
  "Add information about the shards read during search to the metadata of the context"
  [context shard-count]
  (when-let [metadata (meta context)]
    (let [shard-counts-atom (:shard-counts metadata)]
      (swap! shard-counts-atom conj shard-count))))

;; Searching for the granules of one collection
;;
;; Granules are sorted by provider, start date and concept id by default. Elasticsearch can stop as
;; soon as it has a page of results if the first sort key is an indexed number or date and it doesn't
;; have to count the matches. Within one collection the provider is always the same, so it is left out
;; of the sort, and the count is a separate query that Elasticsearch can cache between pages.

(defn- collection-condition-ids
  "Returns the set of collection concept ids if the condition is only a search for them."
  [condition]
  (when (and (= :collection-concept-id (:field condition))
             (:case-sensitive? condition))
    (condp instance? condition
      StringCondition (when-not (:pattern? condition) #{(:value condition)})
      StringsCondition (set (:values condition))
      nil)))

(defn- restricted-to-collection?
  "Returns true if the condition can only match granules in the collection."
  [collection-id condition]
  (if (instance? ConditionGroup condition)
    (let [{:keys [operation conditions]} condition]
      (boolean (if (= :and operation)
                 (some #(restricted-to-collection? collection-id %) conditions)
                 (and (seq conditions)
                      (every? #(restricted-to-collection? collection-id %) conditions)))))
    (= #{collection-id} (collection-condition-ids condition))))

(defn- matches-whole-collection?
  "Returns true if the condition matches every granule in the collection."
  [collection-id condition]
  (cond
    (instance? MatchAllCondition condition) true
    (instance? ConditionGroup condition)
    (let [{:keys [operation conditions]} condition]
      (boolean (if (= :and operation)
                 (every? #(matches-whole-collection? collection-id %) conditions)
                 (some #(matches-whole-collection? collection-id %) conditions))))
    :else (contains? (collection-condition-ids condition) collection-id)))

(defn- unfiltered-collection-id
  "Returns the concept id of the collection if the condition matches exactly the granules in one
  collection. ACLs repeat the collection in the condition, so it may be more than a single search for
  the collection."
  [condition]
  (let [collection-id (->> (tree-seq #(instance? ConditionGroup %) :conditions condition)
                           (some #(first (collection-condition-ids %))))]
    (when (and collection-id
               (restricted-to-collection? collection-id condition)
               (matches-whole-collection? collection-id condition))
      collection-id)))

(defn- default-sort?
  "Returns true if the results of the query are sorted the default way for its concept type."
  [query]
  (= (q2e/query->sort-params query)
     (q2e/query->sort-params (assoc query :sort-keys nil))))

(defn- single-collection-search
  "Returns the :collection-id, the :provider value that its granules have in the sort, and
  the :search-after value without the provider if the query is for a page of all the granules in one
  collection in the default order. Returns nil for any other query."
  [query]
  (let [{:keys [concept-type condition page-size aggregations highlights scroll scroll-id
                search-after]} query]
    (when (and (= :granule concept-type)
               (number? page-size)
               (pos? page-size)
               (not (or (seq aggregations) highlights scroll scroll-id))
               (default-sort? query))
      (when-let [collection-id (unfiltered-collection-id condition)]
        (let [provider (string/lower-case (:provider-id (concepts/parse-concept-id collection-id)))]
          (when (or (nil? search-after)
                    (and (= (count (q2e/query->sort-params query)) (count search-after))
                         (= provider (first search-after))))
            {:collection-id collection-id
             :provider provider
             :search-after (seq (rest search-after))}))))))

(defn- undated?
  "Returns true if the start date in a search after value is the one that Elasticsearch returns for
  granules without a start date."
  [start-date]
  (or (nil? start-date) (= Long/MAX_VALUE start-date)))

(defn- search-page-after
  "Returns the response for the page of granules after the search-after value. Granules without a start
  date are last. Elasticsearch can't skip any granules that are after the page while those could still
  be part of it, so first search as if they were at the start, where the search-after value excludes
  them. That finds the same granules unless there aren't enough dated granules left to fill the page."
  [context index-info page-query]
  (let [[start-date-sort & other-sorts] (:sort page-query)
        dated-sort (cons (util/map-values #(assoc % :missing "_first") start-date-sort) other-sorts)
        response (when-not (undated? (first (:search_after page-query)))
                   (send-query context index-info (assoc page-query :sort dated-sort)))]
    (if (and response
             (= (:size page-query) (count (get-in response [:hits :hits]))))
      response
      (send-query context index-info page-query))))

(defn- send-single-collection-query
  "Returns the response for a page of all the granules in one collection. It is the same as the response
  to the original query."
  [context index-info query-map {:keys [collection-id provider search-after]}]
  (let [collection-query (q2e/query->elastic
                          (qm/query {:concept-type :granule
                                     :condition (qm/string-condition
                                                 :collection-concept-id collection-id true false)}))
        page-query (-> query-map
                       (merge collection-query)
                       (update :sort rest)
                       (assoc :track_total_hits false))
        count-query (merge collection-query
                           {:size 0
                            :timeout (:timeout query-map)})
        [page-response count-response]
        (util/fast-map #(%)
                       [#(if search-after
                           (search-page-after context
                                              index-info
                                              (assoc page-query :search_after search-after))
                           (send-query context index-info page-query))
                        #(send-query context index-info count-query)])]
    (-> page-response
        (assoc-in [:hits :total] (get-in count-response [:hits :total]))
        (assoc :timed_out (boolean (some :timed_out [page-response count-response])))
        (update-in [:hits :hits]
                   (fn [hits]
                     (map #(update % :sort (partial into [provider])) hits))))))

(defmulti send-query-to-elastic
  "Created to trace only the sending of the query off to elastic search."
  (fn [_context query]
    (:page-size query)))

(defmethod send-query-to-elastic :default
  [context query]
  (let [elastic-query (q2e/query->elastic query)
        {sort-params :sort
         aggregations :aggs
         highlights :highlight :as execution-params} (query->execution-params query)
        concept-type (:concept-type query)
        index-info (concept-type->index-info context concept-type query)
        query-map (-> elastic-query
                      (merge execution-params)
                      ;; rename search-after to search_after for ES execution
                      (set/rename-keys {:search-after :search_after})
                      util/remove-nil-keys)]
    (debug "Executing against indexes [" (:index-name index-info) "] the elastic query:"
           (pr-str elastic-query)
           "with sort" (pr-str sort-params)
           "with aggregations" (pr-str aggregations)
           "and highlights" (pr-str highlights))
    (when-let [scroll-id (:scroll-id query-map)]
      (debug "Using scroll-id" scroll-id))
    (when-let [search-after (:search_after query-map)]
      (debug "Using search-after" (pr-str search-after)))
    (let [response (if-let [collection-search (single-collection-search query)]
                     (send-single-collection-query context index-info query-map collection-search)
                     (send-query context index-info query-map))
          shard-count (get-in response [:_shards :total] 0)]
      (add-shard-count-to-context context shard-count)
      ;; Replace the Elasticsearch field names with their query model field names within the results
      (update-in response [:hits :hits]
                 (fn [all-concepts]
                   (map (fn [single-concept-result]
                          (update-in single-concept-result [:_source]
                                     (fn [field]
                                       (set/rename-keys field
                                                        (q2e/elastic-field->query-field-mappings
                                                         concept-type)))))
                        all-concepts))))))

(defmethod send-query-to-elastic :unlimited
  [context query]
  (when (:aggregations query)
    (errors/internal-error!
     "Aggregations are not supported with queries with an unlimited page size."))

  (debug "Executing unlimited page size query with query:"
         (pr-str query))

  ;; Use search_after for efficient deep pagination
  (let [query-with-sort (update query :sort-keys ensure-sort-keys-for-search-after)
        batch-size (es-config/es-unlimited-page-size)
        ;; First request to get total hits
        first-response (send-query-to-elastic
                        context
                        (assoc query-with-sort
                               :page-size batch-size
                               :search-after nil))
        total-hits (get-in first-response [:hits :total :value])]

    ;; Check if we're within the safety limit
    (when (> total-hits (es-config/es-max-unlimited-hits))
      (errors/internal-error!
       (format
        "Query with unlimited page size matched %s items which exceeds maximum of %s. Query: %s"
        total-hits (es-config/es-max-unlimited-hits) (pr-str query))))

    ;; If we got all results in the first batch, return immediately
    (if (<= total-hits batch-size)
      first-response
      ;; Otherwise, use search_after to get all results
      (loop [accumulated-hits (get-in first-response [:hits :hits])
             search-after-values (extract-search-after-values accumulated-hits)
             took-total (:took first-response)
             timed-out (:timed_out first-response)]
        (debug "Accumulated hits so far:" (count accumulated-hits)
               "with total hits:" total-hits
               "and took time:" took-total
               "timed out:" timed-out)
        (if (or (nil? search-after-values)
                (>= (count accumulated-hits) total-hits))
          ;; We've got all results
          (do
            (debug "Returning all results with total hits:" total-hits
                   "and took time:" took-total
                   "timed out:" timed-out)
            ;; Return the first response with the accumulated hits and total took time)
            (-> first-response
                (assoc :took took-total)
                (assoc :timed_out timed-out)
                (assoc-in [:hits :hits] accumulated-hits)))

          (let [next-response (send-query-to-elastic
                               context
                               (assoc query-with-sort
                                      :page-size batch-size
                                      :search-after search-after-values))
                new-hits (get-in next-response [:hits :hits])]
            (debug "Received next batch of hits with size:" (count new-hits)
                   "and took time:" (:took next-response)
                   "timed out:" (:timed_out next-response))
            (recur (concat accumulated-hits new-hits)
                   (extract-search-after-values new-hits)
                   (+ took-total (:took next-response))
                   (or timed-out (:timed_out next-response)))))))))

(defn- granule-match-none?
  "Returns true if this is a granule query with a MatchNone condition, meaning we should skip querying ES."
  [{:keys [concept-type condition]}]
  (and (= concept-type :granule)
       (instance? MatchNoneCondition condition)))

(defn execute-query
  "Executes a query to find concepts. Returns concept id, native id, and revision id."
  [context query]
  (let [start (System/currentTimeMillis)
        e-results (if (granule-match-none? query)
                    (do
                      (info "This is a granule search with MatchNone condition, skip querying ES.")
                      empty-es-results)
                    (send-query-to-elastic context query))
        elapsed (- (System/currentTimeMillis) start)
        hits (get-in e-results [:hits :total :value])]
    (info "Elastic query for concept-type:" (:concept-type query) " and result format: "
          (:result-format query) "took" (:took e-results) "ms. Connection elapsed:" elapsed "ms")
    (when (and (= :unlimited (:page-size query)) (> hits (count (get-in e-results [:hits :hits]))))
      (errors/internal-error! "Failed to retrieve all hits."))
    e-results))

(defn refresh
  "Make changes written to Elasticsearch available for search. See
   https://www.elastic.co/guide/en/elasticsearch/reference/current/indices-refresh.html"
  [context]
  ;; Refresh all indexes in both elastic clusters
  (esi-helper/refresh (context->conn context es-config/elastic-name) nil)
  (esi-helper/refresh (context->conn context es-config/gran-elastic-name) nil))

(defrecord ElasticSearchIndex
           ;; conn is the connection to elastic
           [config conn]

  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
  lifecycle/Lifecycle

  (start
    [this _system]
    (assoc this :conn (es/try-connect (:config this))))

  (stop [this _system] this))

(defn create-elastic-search-index
  "Creates a new instance of the elastic search index."
  [es-cluster-name]
  (cond
    (= es-cluster-name es-config/elastic-name) (->ElasticSearchIndex (es-config/elastic-config) nil)
    (= es-cluster-name es-config/gran-elastic-name) (->ElasticSearchIndex (es-config/gran-elastic-config) nil)
    :else (throw (Exception. (es-config/invalid-elastic-cluster-name-msg es-cluster-name)))))
