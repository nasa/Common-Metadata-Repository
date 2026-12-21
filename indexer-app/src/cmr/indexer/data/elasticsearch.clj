(ns cmr.indexer.data.elasticsearch
  (:require
   [cheshire.core :as json]
   [clj-http.client :as client]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [cmr.common.concepts :as cs]
   [cmr.common.config :refer [defconfig]]
   [cmr.common.lifecycle :as lifecycle]
   [cmr.common.log :as log :refer [info infof warn error]]
   [cmr.common.services.errors :as errors]
   [cmr.common.util :as util]
   [cmr.elastic-utils.connect :as es]
   [cmr.elastic-utils.config :as es-config]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.elastic-utils.es-index-helper :as esi-helper]
   [cmr.elastic-utils.search.es-index :as es-index]
   [cmr.elastic-utils.index-util :as esi]
   [cmr.indexer.config :as config]
   [cmr.indexer.indexer-util :as indexer-util]
   [cmr.indexer.data.concept-parser :as cp]
   [cmr.indexer.data.bulk :as cmr-bulk]
   [cmr.indexer.data.index-set :as idx-set]
   [cmr.indexer.data.index-set-elasticsearch :as index-set-es]
   [cmr.indexer.services.index-set-service :as index-set-svc]
   [cmr.transmit.config :as t-config]))

(def MAX_INT
  "The maximum `integer` type value supported by Elasticsearch, 2^31 - 1"
  2147483647)

(def MAX_TEXT_UTF8_ENCODING_BYTES
  "The maximum size in bytes that a string can be in Elasticsearch to be indexed as text"
  32766)

(defconfig max-bulk-operations-per-request
  "The maximum number of operations to batch in a single request. Be careful when increasing
  this number. If this number gets too big then with a lot of searches and other indexing
  it is easy to get an out of memory exception in elastic search."
  {:default 50
   :type Long})

(defmulti get-elastic-version
  "Get the proper elastic document version for the concept based on type.
  Since this function is also used by bulk indexing, we figure out the concept type based on
  the concept id if the concept type field does not exist."
  (fn [concept]
    (or (:concept-type concept)
        (cs/concept-id->type (:concept-id concept)))))

(defmethod get-elastic-version :collection
  [concept]
  (apply max
         (:transaction-id concept)
         (concat (map :transaction-id (:tag-associations concept))
                 (map :transaction-id (:variable-associations concept))
                 (map :transaction-id (:service-associations concept))
                 (map :transaction-id (:tool-associations concept))
                 (map :transaction-id (:generic-associations concept)))))

(defmethod get-elastic-version :variable
  [concept]
  (apply max
         (:transaction-id concept)
         (map :transaction-id (:variable-associations concept))))

(defmethod get-elastic-version :service
  [concept]
  (apply max
         (:transaction-id concept)
         (map :transaction-id (:service-associations concept))))

(defmethod get-elastic-version :subscription
  [concept]
  (:transaction-id concept))

(defmethod get-elastic-version :tool
  [concept]
  (apply max
         (:transaction-id concept)
         (map :transaction-id (:tool-associations concept))))

(defmethod get-elastic-version :default
  [concept]
  (:revision-id concept))

(defn- get-elastic-id
  "Create the proper elastic document id for normal indexing or all-revisions indexing"
  [concept-id revision-id all-revisions-index?]
  (if (and
       (or (= :collection (cs/concept-id->type concept-id))
           (= :variable (cs/concept-id->type concept-id))
           (= :service (cs/concept-id->type concept-id))
           (= :tool (cs/concept-id->type concept-id))
           (= :subscription (cs/concept-id->type concept-id))
           (cs/generic-concept? (cs/concept-id->type concept-id)))
       all-revisions-index?)
    (str concept-id "," revision-id)
    concept-id))

(defmulti parsed-concept->elastic-doc
  "Returns elastic json that can be used to insert into Elasticsearch for the
  given concept"
  (fn [_context concept _parsed-concept]
    (cs/concept-id->type (:concept-id concept))))

(defn- index-set->resharded-indexes
  "Given a map of concepts and their index mappings, return all indexes whose names
   end with `_\\d+_shards`, as a list of maps like:
   {:concept-type ..., :index-key ..., :index-name-without-id ..., :num-shards ...}"
  [concepts-map]
  (for [[concept-type index-map] (:concepts concepts-map)
        [index-key index-name] index-map
        :let [m (re-matches #".*_(\d+)_shards$" index-name)]
        :when m]
    {:concept-type concept-type
     :index-key (name index-key)
     :index-name-without-id (string/replace-first index-name #".*?_" "")
     :num-shards (parse-long (second m))}))

(defn reconcile-resharded-indexes
  "Update existing canonical index configs in expected-index-set
   based on resharded-indexes.

   For each resharded index:
   - If an index with name = index-name-without-id already exists, do nothing.
   - Otherwise, find the index in the given concept-type whose canonical key name
     matches the resharded index-name-without-id.
   - Update that index's :name to index-name-without-id and
     :settings :index :number_of_shards to num-shards.
   - Leave all other fields untouched."
  [expected-index-set resharded-indexes]
  (reduce
    (fn [updated-set {:keys [concept-type index-key index-name-without-id num-shards]}]
      (let [indexes-path [:index-set (keyword concept-type) :indexes]
            indexes (get-in updated-set indexes-path)
            ;; Check if the resharded index name already exists
            index-exists? (some #(= (:name %) index-name-without-id) indexes)]
        (if index-exists?
          ;; Skip if the index already exists
          updated-set
          ;; Otherwise update the matching canonical index
          (update-in updated-set indexes-path
                     (fn [idxs]
                       (mapv (fn [index]
                               (if (= (:name index) index-key)
                                 (-> index
                                     (assoc :name index-name-without-id)
                                     (assoc-in [:settings :index :number_of_shards] num-shards))
                                 index))
                             idxs))))))
    expected-index-set
    resharded-indexes))

(defn- expected-index-set
  "Returns the existing index set combined with the base index set CMR requires for the given
  elastic cluster. With no existing index set this is the index set a reset creates."
  [elastic-name existing-index-set]
  (let [;; We use the extra granule indexes from the existing configured index set when determining the expected gran elastic index set.
        extra-granule-indexes (idx-set/index-set->extra-granule-indexes existing-index-set)
        existing-resharded-indexes (index-set->resharded-indexes (:index-set existing-index-set))

        ;; setup the expected base index set of the required indexes
        expected-base-index-set (if (= elastic-name es-config/gran-elastic-name)
                                  (idx-set/gran-base-index-set extra-granule-indexes)
                                  (idx-set/non-gran-base-index-set))
        expected-base-index-set (reconcile-resharded-indexes expected-base-index-set existing-resharded-indexes)
        ;; add the concepts map to the expected base index set
        indexes-w-added-concepts (index-set-svc/prune-index-set (:index-set expected-base-index-set) elastic-name)
        expected-base-index-set (assoc-in expected-base-index-set [:index-set :concepts]
                                                     (:concepts indexes-w-added-concepts))]
    ;; merge in the existing index-set with the required to get the expected
    (util/deep-merge existing-index-set expected-base-index-set)))

(defn- get-existing-and-expected-index-sets
  "Returns the existing index set and the expected set for the specific given elastic cluster.
  The expected index set is just the combo of the existing index set with the base index set CMR requires.
  We only care that existing index set has, at least, the required base indexes."
  [context elastic-name]
  (let [existing-index-set (index-set-es/get-index-set context elastic-name idx-set/index-set-id)
        existing-index-set (util/remove-nils-empty-maps-seqs existing-index-set)]
    [existing-index-set (expected-index-set elastic-name existing-index-set)]))

(defn index-set-requires-update?
  "Returns true if the existing index set does not match the expected index set and requires
  update. Takes either the context which will be used to request index sets or the existing
  and expected index sets.
  This does not compare the :concepts values when determining update status because that is a dynamic map that is not known by CMR."
  [existing-index-set expected-index-set]
  (let [existing-index-set-without-concepts (update-in existing-index-set [:index-set] dissoc :concepts :revision-id :deleted)
        expected-index-set-without-concepts (update-in expected-index-set [:index-set] dissoc :concepts :revision-id :deleted)]
    (not= existing-index-set-without-concepts expected-index-set-without-concepts)))

(defn cluster-requires-update?
  "Returns true if the existing index set does not match the expected index set and requires
  update. Takes either the context which will be used to request index sets or the existing
  and expected index sets."
  [context es-cluster-name]
  (let [_ (es-config/validate-elastic-name es-cluster-name)
        [existing-index-set expected-index-set] (get-existing-and-expected-index-sets context es-cluster-name)]
    (index-set-requires-update? existing-index-set expected-index-set)))

(defn- create-collections-alias
  "Points the collections search alias at the collections index."
  [context]
  (esi/create-index-alias (indexer-util/context->conn context es-config/elastic-name)
                          (idx-set/collections-index)
                          (idx-set/collections-index-alias)))

(defn create-default-indexes
  "Create elastic indexes for each index name for both es clusters."
  [context]
  (let [;; setup for non-gran cluster
        [existing-non-gran-index-set expected-non-gran-index-set] (get-existing-and-expected-index-sets context es-config/elastic-name)
        ;; setup for gran cluster
        [existing-gran-index-set expected-gran-index-set] (get-existing-and-expected-index-sets context es-config/gran-elastic-name)

        ;; If any cluster is missing, we will perform a unified save to Oracle to get the revision-id
        revision-id (when (or (nil? existing-non-gran-index-set)
                              (nil? existing-gran-index-set))
                      (let [combined (util/deep-merge expected-non-gran-index-set expected-gran-index-set)]
                        (index-set-svc/save-index-set-to-mdb context combined)))]

    (cond
      ;; Check if we need to create
      (nil? existing-non-gran-index-set)
      (do
        (index-set-svc/update-index-set context es-config/elastic-name expected-non-gran-index-set revision-id)
        (create-collections-alias context))

      ;; Check if exist and needs update
      (index-set-requires-update? existing-non-gran-index-set expected-non-gran-index-set)
      (do
        (warn "Non-gran index set does not match. You may want to update it. This is separate manual call you'll need to make.")
        (warn "Expected:" (pr-str expected-non-gran-index-set))
        (warn "Actual:" (pr-str existing-non-gran-index-set)))

      :else
      (info "Non-gran index set exists and matches."))


    (cond
      ;; Check if we need to create
      (nil? existing-gran-index-set)
      (do
        (warn "Gran index set does not exist so creating it.")
        (index-set-svc/update-index-set context es-config/gran-elastic-name expected-gran-index-set revision-id))

      ;; Check if we need to update
      (index-set-requires-update? existing-gran-index-set expected-gran-index-set)
      (do
        (warn "Gran index set does not match you may want to update it. This is separate manual call you'll need to make.")
        (warn "Expecting:" (pr-str expected-gran-index-set))
        (warn "Actual:" (pr-str existing-gran-index-set)))

      :else
      (info "Gran index set exists and matches."))))

(defn update-indexes
  "Updates the indexes to make sure they have the required base mappings along with their dynamic mappings"
  [context params]
  (let [;; setup non-gran cluster index set
        [existing-non-gran-index-set expected-non-gran-index-set] (get-existing-and-expected-index-sets context es-config/elastic-name)
        ;; setup gran cluster index set
        [existing-gran-index-set expected-gran-index-set] (get-existing-and-expected-index-sets context es-config/gran-elastic-name)

        non-gran-update? (or (= "true" (:force params))
                             (index-set-requires-update? existing-non-gran-index-set expected-non-gran-index-set))

        gran-update? (or (= "true" (:force params))
                         (index-set-requires-update? existing-gran-index-set expected-gran-index-set))
]
    (when (or non-gran-update? gran-update?)
      ;; because we have to update the revision-id of both indexes if one needs an update, we need to trigger both update options
      (let [revision-id (let [combined (util/deep-merge expected-non-gran-index-set expected-gran-index-set)]
                          (index-set-svc/save-index-set-to-mdb context combined))]
        ;; update non gran
        (index-set-svc/validate-requested-index-set context es-config/elastic-name expected-non-gran-index-set true)
        (index-set-svc/update-index-set context es-config/elastic-name expected-non-gran-index-set revision-id)
        (info "Creating collection index alias.")
        (let [coll-alias-indexes (esi/get-indexes-mapped-to-alias (indexer-util/context->conn context es-config/elastic-name)
                                                                  (idx-set/collections-index-alias))]
          (when (nil? coll-alias-indexes)
            (let [collections-index (get-in existing-non-gran-index-set [:index-set :concepts :collection :collections-v2])]
              (if (nil? collections-index)
                (errors/throw-service-error
                  :internal-error
                  "Could not find collections index in non-gran cluster when trying to attach the collections alias to it. Index-set is in bad state. Please add back in the collection index."))
              (esi/create-index-alias (indexer-util/context->conn context es-config/elastic-name)
                                      collections-index
                                      (idx-set/collections-index-alias)))))

        ;; update gran
        (index-set-svc/validate-requested-index-set context es-config/gran-elastic-name expected-gran-index-set true)
        (index-set-svc/update-index-set context es-config/gran-elastic-name expected-gran-index-set revision-id)))))

(defn delete-granule-index
  "Delete an elastic index by name"
  [context index]
  (info (format "Deleting granule index %s from elastic" index))
  (try
    (assoc (esi/delete-index
            (indexer-util/context->conn context es-config/gran-elastic-name)
            index)
           :status 200)
    (catch Throwable e
      (error e (str "Failed to delete granule index: "
                    (pr-str index)))
      {:status (or (:status (ex-data e)) 500)})))

;; The metadata versions of the default indexes after the last reset, by elastic cluster name
(defonce ^:private index-versions-after-reset (atom {}))

(defn- default-index-sets
  "Returns the index set a reset creates for each elastic cluster."
  []
  {es-config/elastic-name (expected-index-set es-config/elastic-name nil)
   es-config/gran-elastic-name (expected-index-set es-config/gran-elastic-name nil)})

(defn- cluster-without-default-index-set
  "Returns the name of a cluster whose index set is missing or differs from the default one, for
  example with extra granule indexes, resharded indexes or rebalancing collections."
  [context default-index-sets]
  (some (fn [[elastic-name default-index-set]]
          (let [existing-index-set (util/remove-nils-empty-maps-seqs
                                    (index-set-es/get-index-set context elastic-name idx-set/index-set-id))]
            (when (or (nil? existing-index-set)
                      (index-set-requires-update? existing-index-set
                                                  (util/remove-nils-empty-maps-seqs default-index-set)))
              elastic-name)))
        default-index-sets))

(defn- changed-index-names
  "Returns the names of the given indexes that were written to, changed or removed since the last
  reset."
  [conn elastic-name index-names]
  (let [written (set (esi-helper/written-index-names conn index-names))
        versions (esi-helper/metadata-versions conn index-names)
        versions-after-reset (get @index-versions-after-reset elastic-name)]
    (filter (fn [index-name]
              (or (contains? written index-name)
                  (not (contains? versions index-name))
                  (when-let [version-after-reset (get versions-after-reset index-name)]
                    (not= version-after-reset (get versions index-name)))))
            index-names)))

(defn- reset-changed-indexes
  "Resets the default index sets by recreating only the indexes that were written to, changed or
  removed since the last reset, and deletes any other index set. Recreating each index costs a
  cluster state update, and most tests touch only a few of the indexes. The indexes are recreated
  rather than emptied with a delete by query because documents are indexed with external versions,
  and the tombstones a delete leaves behind can reject the lower revision ids metadata db hands out
  again after its own reset."
  [context default-index-sets]
  (index-set-svc/delete-other-index-sets context idx-set/index-set-id)
  (doseq [[elastic-name index-set] default-index-sets
          :let [index-names (index-set-svc/get-index-names index-set elastic-name)
                changed (changed-index-names (indexer-util/context->conn context elastic-name)
                                             elastic-name
                                             index-names)]]
    (infof "Reset recreates %d of %d indexes in %s: %s"
           (count changed) (count index-names) elastic-name (pr-str changed))
    (index-set-svc/recreate-indices context elastic-name index-set changed)
    (when (some #{(idx-set/collections-index)} changed)
      (create-collections-alias context)))
  ;; metadata db has been reset too, so save the index set again as a full reset does. Saving it
  ;; last leaves metadata db untouched for the full reset if anything above fails.
  (let [revision-id (index-set-svc/save-index-set-to-mdb
                     context
                     (util/deep-merge (get default-index-sets es-config/elastic-name)
                                      (get default-index-sets es-config/gran-elastic-name)))]
    (doseq [[elastic-name index-set] default-index-sets]
      (index-set-svc/index-requested-index-set context index-set elastic-name revision-id))))

(defn- try-reset-changed-indexes
  "Resets only the changed indexes when the default index sets are in place. Returns true when it
  did, and false when a full reset is needed."
  [context default-index-sets]
  (try
    (if-let [elastic-name (cluster-without-default-index-set context default-index-sets)]
      (do
        (infof "The index set in %s is missing or not the default one, so reset recreates every index."
               elastic-name)
        false)
      (do
        (reset-changed-indexes context default-index-sets)
        true))
    (catch Exception e
      (warn e "Recreating only the changed indexes failed, falling back to a full reset.")
      false)))

(defn- delete-default-indexes
  "Deletes the default indexes that are still present after the index sets were deleted, such as
  ones missing from an index set a test replaced."
  [context default-index-sets]
  (doseq [[elastic-name index-set] default-index-sets
          :let [es-store (indexer-util/context->es-store context elastic-name)
                index-names (index-set-svc/get-index-names index-set elastic-name)]
          index-name (keys (esi-helper/metadata-versions (:conn es-store) index-names))]
    (index-set-es/delete-index es-store index-name)))

(defn- record-index-versions!
  "Remembers the metadata versions of the default indexes, so the next reset can tell which changed."
  [context default-index-sets]
  (reset! index-versions-after-reset
          (into {}
                (for [[elastic-name index-set] default-index-sets]
                  [elastic-name (esi-helper/metadata-versions
                                 (indexer-util/context->conn context elastic-name)
                                 (index-set-svc/get-index-names index-set elastic-name))]))))

(defn reset-es-store
  "Delete elasticsearch indexes via deleting the index-set and re-create them via index-set app. A nuclear option just for the development team.
  When the default index sets are still in place, only the indexes that changed since the last reset are recreated."
  [context]
  (warn "Resetting the Elasticsearch store. This deletes indexes and is only meant for development and testing.")
  (let [default-index-sets (default-index-sets)]
    (when-not (try-reset-changed-indexes context default-index-sets)
      (index-set-svc/reset context)
      (delete-default-indexes context default-index-sets)
      (create-default-indexes context))
    (record-index-versions! context default-index-sets)))

(defrecord ESstore
           [;; configuration of host, port and admin-token for elasticsearch
            config

            ;; The connection to elasticsearch
            conn

            ;; name of this es store
            ^String es-cluster-name]

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
  lifecycle/Lifecycle

  (start
    [this _system]
    (let [conn (es/try-connect (:config this))
          this (assoc this :conn conn)]
      ;; this is creating the index set index with the list of indexes in Elastic... do we want them to be a different list in each cluster? Right now, the non-gran cluster has this index
      ;; unless we want a copy of this index set in each cluster with it being accurate to that specific index, or it only goes to the non-gran cluster...let's try the non-gran cluster only and see what it does
      (index-set-es/create-index this (config/idx-cfg-for-index-sets (:es-cluster-name this)))
      this))

  (stop [this _system]
    this))

(def ^:private elastic-http-try-count->wait-before-retry-time
  "A map of of the previous number of tries to communicate with Elasticsearch over http to the amount
  of time to wait before retrying an http request. Will stop retrying if the number of requests
  exceeds what is configured here. Bulk indexing is expected to succeed everytime so this is fairly
  aggressive about retrying and waiting."
  {1 100
   2 1000
   ;; 10 seconds
   3 (* 10 util/second-as-milliseconds)
   ;; 5 minutes
   4 (* 5 60 util/second-as-milliseconds)})

(defn elastic-retry-handler
  "A custom http retry handler for use with elastic connections"
  [ex try-count _http-context]
  (when-let [sleep-time (elastic-http-try-count->wait-before-retry-time try-count)]
    (warn (format "Elasticsearch HTTP Request failed due to %s. %s try. Waiting %s ms before retrying."
                  (.getMessage ex) try-count sleep-time))
    (Thread/sleep sleep-time)
    true))

(defn create-elasticsearch-store
  "Creates the Elasticsearch store."
  [config es-cluster-name]
  (->ESstore config nil es-cluster-name))

(defn- try-elastic-operation
  "Attempt to perform the operation in Elasticsearch, handles exceptions.
  f is the operation function to Call
  conn is the elastisch connection
  es-index is the elasticsearch index name
  es-type is the elasticsearch mapping
  es-doc is the elasticsearch document to be passed on to elasticsearch
  elastic-id is the _id of the document in the index
  revision-id is the version of the document in elasticsearch"
  [f conn es-index es-type es-doc elastic-id revision-id]
  (let [options {:version revision-id :version_type "external_gte"}]
    (try
      (f conn es-index es-type elastic-id es-doc options)
      (catch clojure.lang.ExceptionInfo e
        (let [body (get-in (ex-data e) [:body])
              status (:status (ex-data e))
              parsed-body (if (string? body)
                            (try
                              (json/decode body true)
                              (catch Exception _
                                body))
                            body)]
          {:error parsed-body :status status})))))

(defn- context->es-config
  "Returns the elastic config in the context"
  [context es-cluster-name]
  (get-in context [:system (es-config/elastic-name-str->keyword es-cluster-name) :config]))

(defn parse-non-tombstone-associations
  "Returns the parsed associations that are not tombstones"
  [context associations]
  (map #(cp/parse-concept context %) (filter #(not (:deleted %)) associations)))

(defn- non-tombstone-concept->bulk-elastic-doc
  "Takes a non-tombstoned concept map (a normal revision) and returns an elastic document suitable
   for bulk indexing."
  [context concept]
  (let [parsed-concept (cp/parse-concept context concept)]
    (parsed-concept->elastic-doc context concept parsed-concept)))

(defn- concept->bulk-elastic-docs
  "Converts a concept map into an elastic document suitable for bulk indexing. A concept that can't
  be converted is logged, passed to on-error if given, and skipped."
  [context concept {:keys [all-revisions-index? on-error] :as options}]
  (try
    (let [{:keys [concept-id revision-id]} concept
          elastic-version (get-elastic-version concept)
          concept (-> concept
                      (update :tag-associations #(parse-non-tombstone-associations context %))
                      (update :variable-associations #(parse-non-tombstone-associations context %))
                      (update :service-associations #(parse-non-tombstone-associations context %))
                      (update :tool-associations #(parse-non-tombstone-associations context %))
                      (update :generic-associations #(parse-non-tombstone-associations context %)))
          elastic-id (get-elastic-id concept-id revision-id all-revisions-index?)
          index-names (idx-set/get-concept-index-names
                       context concept-id revision-id options concept)
          elastic-doc (if (:deleted concept)
                        ;; The concept is a tombstone
                        (parsed-concept->elastic-doc context concept concept)
                        ;; The concept is not a tombstone
                        (non-tombstone-concept->bulk-elastic-doc context concept))]

      ;; elastic-doc may be nil if the concept has a delete time in the past
      (when elastic-doc
        (let [elastic-doc (merge elastic-doc
                                 {:_id elastic-id
                                  :version elastic-version
                                  :version_type "external_gte"})]
          ;; Return one elastic document for each index we're writing to.
          (util/doall-recursive (mapv #(assoc elastic-doc :_index %) index-names)))))

    (catch Throwable e
      (error e (str "Skipping failed catalog item. Exception trying to convert concept to elastic doc:"
                    (pr-str concept)))
      (when on-error
        (on-error concept))
      nil)))

(defn prepare-batch
  "Convert a batch of concepts into elastic docs for bulk indexing."
  [context concept-batch options]
  (doall
   (->> concept-batch
        (pmap #(concept->bulk-elastic-docs context % options))
        ;; Remove nils because some granules may fail with an exception and return nil.
        ;; or they may have been excluded because of delete time.
        (filter identity)
        flatten)))

(defn- handle-bulk-index-response
  "Logs and returns the :_id, :status and :error of each doc that failed, other than version
  conflicts (409) and deletes that aren't found (404). A response without items failed as a whole."
  [docs response]
  (let [failures (if-let [items (:items response)]
                   (for [item items
                         :let [[operation {:keys [status] :as result}] (first item)
                               expected-status? (if (= :delete operation) #{404 409} #{409})]
                         :when (and status (> status 399) (not (expected-status? status)))]
                     (select-keys result [:_id :status :error]))
                   (for [{:keys [_id]} docs]
                     (merge {:_id _id} (select-keys response [:status :error]))))]
    (doseq [{:keys [_id status error]} failures]
      (log/error (format "[%s] failed bulk indexing with status [%s] and error [%s]" _id status error)))
    failures))

(def ^:private merge-suggestion-script
  "Painless script that merges a suggestion into the stored one: a newer run replaces it, an older
  run is ignored, the same run merges permissions, and on an _id collision the smaller key wins."
  (slurp (io/resource "painless/merge_suggestion.painless")))

(defn- suggestion-merge-operations
  "Bulk update operations that merge each suggestion doc into its stored copy."
  [docs]
  (mapcat (fn [{:keys [_id _index] :as doc}]
            [{"update" {:_index _index :_id _id :retry_on_conflict 5}}
             {:scripted_upsert true
              :script {:lang "painless"
                       :source merge-suggestion-script
                       :params {:doc (dissoc doc :_id :_index)}}
              :upsert {}}])
          docs))

(defn- failed-bulk-operations
  "Returns [operation-pair item] for each operation that failed. A response without items failed
  as a whole."
  [operations response]
  (let [pairs (partition 2 operations)]
    (if-let [items (seq (:items response))]
      (remove (fn [[_ item]] (< (get-in item [:update :status] 500) 300))
              (map vector pairs items))
      (map vector pairs (repeat response)))))

(defn- merge-suggestion-batch
  "Merges a batch of suggestion documents, retrying failures. Returns the number of suggestions that
  still failed. Throws when the last attempt fails as a whole request."
  [conn docs]
  (loop [operations (suggestion-merge-operations docs)
         attempt 1]
    (let [response (try
                     (es-helper/bulk conn operations)
                     (catch Exception e
                       {:error (str e)}))
          failed (failed-bulk-operations operations response)
          first-failure (pr-str (second (first failed)))]
      (cond
        (empty? failed) 0

        (< attempt 3) (do
                        (warn (format "Retrying %d autocomplete suggestions after attempt %d: %s"
                                      (count failed) attempt first-failure))
                        (Thread/sleep (* 1000 attempt))
                        (recur (mapcat first failed) (inc attempt)))

        (:items response) (do
                            (error (format "Failed to merge %d autocomplete suggestions: %s"
                                           (count failed) first-failure))
                            (count failed))

        :else (errors/internal-error!
               (str "Failed to merge autocomplete suggestions: " (pr-str response)))))))

(defn bulk-merge-autocomplete-suggestions
  "Merges suggestion documents into the ones stored in Elasticsearch, retrying failures. Returns the
  number of suggestions that still failed. Throws when a whole request still fails."
  [context docs]
  (let [conn (indexer-util/context->conn context es-config/elastic-name)]
    (reduce (fn [num-failed docs-batch]
              (+ num-failed (merge-suggestion-batch conn docs-batch)))
            0
            (partition-all (max-bulk-operations-per-request) docs))))

(defn bulk-index-documents
  "Save a batch of documents in Elasticsearch. Returns the :_id, :status and :error of each one that
  failed."
  ([context docs es-cluster-name]
   (bulk-index-documents context docs es-cluster-name nil))
  ([context docs es-cluster-name {:keys [all-revisions-index?]}]
   (reduce (fn [failures docs-batch]
             (let [bulk-operations (cmr-bulk/create-bulk-index-operations docs-batch all-revisions-index?)
                   conn (indexer-util/context->conn context es-cluster-name)
                   response (es-helper/bulk conn bulk-operations)]
               (into failures (handle-bulk-index-response docs-batch response))))
           []
           (partition-all (max-bulk-operations-per-request) docs))))

(defn get-es-cluster-conn
  [context es-index-or-alias]
  ;; if es-index-or-alias is granule type then get granule connection, else get the non-gran cluster connection
  (let [cluster-name (indexer-util/get-es-cluster-name-by-index-or-alias es-index-or-alias)]
    (indexer-util/context->conn context (keyword cluster-name))))

(defn save-document-in-elastic
  "Save the document in Elasticsearch, raise error if failed."
  [context es-indexes es-type es-doc concept-id revision-id elastic-version options]
  (doseq [es-index es-indexes]
    (let [conn (get-es-cluster-conn context es-index)
          {:keys [ignore-conflict? all-revisions-index?]} options
          elastic-id (get-elastic-id concept-id revision-id all-revisions-index?)
          result (try-elastic-operation
                  es-helper/put conn es-index es-type es-doc elastic-id elastic-version)]
      (when (:error result)
        (if (= 409 (:status result))
          (if ignore-conflict?
            (infof "Ignore conflict: %s" (str result))
            (errors/throw-service-error
             :conflict
             (format "Save to Elasticsearch failed %s" (str result))))
          (errors/internal-error!
           (format "Save to Elasticsearch failed %s" (str result))))))))

(defn get-document
  "Get the document from Elasticsearch, raise error if failed."
  [context es-index es-type elastic-id]
  (let [es-cluster-name (es-index/get-es-cluster-name-from-concept-id elastic-id)]
    (es-helper/doc-get (indexer-util/context->conn context es-cluster-name) es-index es-type elastic-id)))

(defn delete-document
  "Delete the document from Elasticsearch, raise error if failed."
  ([context es-indexes es-type concept-id revision-id elastic-version]
   (delete-document context es-indexes es-type concept-id revision-id elastic-version nil))
  ([context es-indexes _es-type concept-id revision-id elastic-version options]
   (doseq [es-index es-indexes]
     ;; Cannot use elasticsearch for deletion as we require special headers on delete
     (let [es-cluster-name (es-index/get-es-cluster-name-from-concept-id concept-id)
           {:keys [admin-token]} (context->es-config context es-cluster-name)
           {:keys [uri http-opts]} (indexer-util/context->conn context es-cluster-name)
           {:keys [ignore-conflict? all-revisions-index?]} options
           elastic-id (get-elastic-id concept-id revision-id all-revisions-index?)
           delete-url (if elastic-version
                        (format "%s/%s/_doc/%s?version=%s&version_type=external_gte"
                                uri es-index elastic-id elastic-version)
                        (format "%s/%s/_doc/%s" uri es-index elastic-id))
           response (client/delete delete-url
                                   (merge http-opts
                                          {:headers {"Authorization" admin-token
                                                     "Confirm-delete-action" "true"
                                                     :client-id t-config/cmr-client-id}
                                           :throw-exceptions false}))
           status (:status response)]
       (when-not (some #{200 404} [status])
         (if (= 409 status)
           (if ignore-conflict?
             (infof "Ignore conflict: %s" (str response))
             (errors/throw-service-error :conflict (str "Delete from Elasticsearch failed " (str response))))
           (errors/internal-error! (str "Delete from Elasticsearch failed " (str response)))))))))
