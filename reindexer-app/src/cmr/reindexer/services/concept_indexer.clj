(ns cmr.reindexer.services.concept-indexer
  "Loads concepts from the database and writes them to Elasticsearch in bulk, using the embedded
  indexer."
  (:require
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common-app.services.kms-lookup :as kms-lookup]
   [cmr.common.cache.in-memory-cache :as mem-cache]
   [cmr.common.hash-cache :as hash-cache]
   [cmr.common.log :refer [warn]]
   [cmr.common.util :as util]
   [cmr.elastic-utils.config :as es-config]
   [cmr.indexer.data.concepts.deleted-granule :as deleted-granule]
   [cmr.indexer.data.concepts.granule :as granule]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as index-set]
   [cmr.indexer.data.metrics-fetcher :as metrics-fetcher]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]
   [cmr.redis-utils.config :as redis-config]
   [cmr.redis-utils.redis :as redis]
   [cmr.transmit.metadata-db :as metadata-db]))

(def ^:private parent-collection-cache-size
  "Number of parent collections kept parsed in memory while their granules are indexed."
  2000)

(def ^:private write-retry-waits
  "Milliseconds to wait before each retry of documents Elasticsearch had no room for."
  [1000 5000 15000])

(defn- tombstone->deleted-granule-doc
  "Returns the deleted-granules document the indexer writes when a granule is deleted."
  [{:keys [concept-id revision-id] :as tombstone}]
  (assoc (deleted-granule/deleted-granule->elastic-doc tombstone)
         :_id concept-id
         :_index index-set/deleted-granules-index-alias
         :version revision-id
         :version_type "external_gte"))

(defn with-fresh-caches
  "Returns the system with fresh copies of what the embedded indexer caches for documents of the concept
  type and never updates itself."
  [system concept-type]
  (case concept-type
    ;; Not one cache for all jobs: parallel scans would keep making it repeat each other's lookups.
    :granule (assoc-in system [:embedded-systems :indexer :caches granule/parent-collection-cache-key]
                       (mem-cache/create-in-memory-cache
                        :lru {} {:threshold parent-collection-cache-size}))
    ;; Without the metrics, collections get a usage score of 0.
    :collection (do
                  (metrics-fetcher/refresh-cache {:system (get-in system [:embedded-systems :indexer])})
                  system)
    system))

(defn- read-once
  "Returns a view of the hash cache that reads each field only once."
  [cache]
  (let [get-value (memoize (partial hash-cache/get-value cache))]
    (reify hash-cache/CmrHashCache
      (get-value [_ cache-key field]
        (get-value cache-key field)))))

(defn- convert
  "Returns the documents of the concepts, and the concepts that can't be converted."
  [context concepts]
  (let [unconverted (atom [])
        ;; Each lookup in these reads the whole list of a keyword scheme from Redis.
        context (reduce #(update-in %1 [:system :caches %2] read-once)
                        context
                        [kms-lookup/kms-short-name-cache-key kms-lookup/kms-umm-c-cache-key])
        docs (index-service/prepare-batch context concepts {:on-error #(swap! unconverted conj %)})]
    [docs @unconverted]))

(defn- check-lookups
  "Throws while something that converting needs is down, so good concepts aren't given up as bad ones."
  [context concept-type unconverted]
  (when-let [{:keys [concept-id]} (first unconverted)]
    (metadata-db/get-latest-concept context concept-id false)
    ;; Not redis/healthy?, which also needs a Redis that isn't used here.
    (when-not (redis/reachable? (redis-config/redis-read-conn-opts))
      (throw (Exception. "Redis is down")))
    (index-set/get-concept-type-index-names context)
    (when (= :collection concept-type)
      (acl-fetcher/get-acls context [:catalog-item]))))

(defn- convert-with-retry
  [context concept-type concepts]
  (let [[docs unconverted] (convert context concepts)
        _ (check-lookups context concept-type unconverted)
        ;; While Redis is down some collections convert, but without their KMS fields.
        [good-docs to-retry] (if (and (= :collection concept-type) (seq unconverted))
                               [[] concepts]
                               [docs unconverted])
        [retried-docs still-unconverted] (convert context to-retry)]
    (check-lookups context concept-type still-unconverted)
    [(concat good-docs retried-docs) still-unconverted]))

(defn- find-superseded
  "Returns the ids of the concepts whose latest revision is no longer the one that was loaded."
  [db concept-type provider concepts]
  (let [id->revision-id (into {} (concepts/get-latest-concept-id-revision-id-tuples
                                  db concept-type provider (map :concept-id concepts)))]
    (into #{}
          (comp (remove #(= (:revision-id %) (id->revision-id (:concept-id %)))) (map :concept-id))
          concepts)))

(defn- temporary?
  "Returns true for a failure caused by the state of Elasticsearch rather than by the document."
  [{:keys [status]}]
  (or (nil? status) (= 429 status) (>= status 500)))

(defn- write
  "Writes the documents, retrying temporary failures. Returns the number of :failures and of
  :conflicts, documents with a newer version in Elasticsearch. Throws when the last retry fails."
  [{:keys [stop-signal]} context docs cluster]
  (loop [docs docs
         [wait & waits] write-retry-waits
         totals {:failures 0 :conflicts 0}]
    (let [{:keys [failures conflicts]} (es/bulk-index-documents context docs cluster)
          failed-ids (into #{} (comp (filter temporary?) (map :_id)) failures)
          totals (merge-with + totals {:failures (count (remove temporary? failures))
                                       :conflicts conflicts})]
      (cond
        (empty? failed-ids) totals

        wait (do
               (warn (format "Retrying %d documents in %d ms: %s"
                             (count failed-ids) wait (pr-str (first (filter temporary? failures)))))
               (deref stop-signal wait nil)
               (recur (filter (comp failed-ids :_id) docs) waits totals))

        :else (throw (ex-info (format "Elasticsearch didn't accept %d documents" (count failed-ids))
                              {:failure (first (filter temporary? failures))}))))))

(defn index-concepts
  "Indexes the latest revisions of the given concepts, which must be of one type and provider. Returns
  the number of concepts loaded, missing from the database and expired, the number of failures and
  of conflicts, concepts with a newer revision, and the milliseconds spent on each step."
  [{:keys [db embedded-systems] :as system} concept-type provider concept-ids]
  (let [context {:system (:indexer embedded-systems)}
        [load-ms concepts] (util/time-execution
                            ;; Not the scanned revisions: Elasticsearch forgets the versions of
                            ;; deleted documents, so an older revision could bring one back.
                            (doall (concepts/get-latest-concepts db concept-type provider concept-ids)))
        [convert-ms [concept-docs unconverted]] (util/time-execution
                                                 (convert-with-retry context concept-type concepts))
        ;; Associations are read after the concept and count towards its document's version, so an old
        ;; revision can get a version as high as that of a newer one. Granules don't have that problem.
        superseded (if (= :granule concept-type)
                     #{}
                     (find-superseded db concept-type provider concepts))
        [superseded-docs current-docs] ((juxt filter remove) (comp superseded :_id) concept-docs)
        docs (into (vec current-docs)
                   (map tombstone->deleted-granule-doc)
                   (when (= :granule concept-type)
                     (filter :deleted concepts)))
        [write-ms {:keys [failures conflicts]}] (util/time-execution
                                                 (write system context docs
                                                        (if (= :granule concept-type)
                                                          es-config/gran-elastic-name
                                                          es-config/elastic-name)))]
    {:loaded (count concepts)
     :missing (- (count concept-ids) (count concepts))
     ;; The indexer makes no doc for a concept whose delete time has passed.
     :expired (- (count concepts) (count unconverted) (count (distinct (map :_id concept-docs))))
     :failed (+ (count unconverted) failures)
     :conflicts (+ conflicts (count superseded-docs))
     :load-ms load-ms
     :convert-ms convert-ms
     :write-ms write-ms}))
