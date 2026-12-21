(ns cmr.reindexer.services.granule-indexer
  "Loads granules from the database and writes them to Elasticsearch in bulk, using the embedded
  indexer."
  (:require
   [cmr.common.cache :as cache]
   [cmr.common.util :as util]
   [cmr.elastic-utils.config :as es-config]
   [cmr.indexer.data.concepts.deleted-granule :as deleted-granule]
   [cmr.indexer.data.concepts.granule :as granule]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as index-set]
   [cmr.indexer.services.index-service :as index-service]
   [cmr.metadata-db.data.concepts :as concepts]))

(defn- tombstone->deleted-granule-doc
  "Returns the deleted-granules document the indexer writes when a granule is deleted."
  [{:keys [concept-id revision-id] :as tombstone}]
  (assoc (deleted-granule/deleted-granule->elastic-doc tombstone)
         :_id concept-id
         :_index index-set/deleted-granules-index-alias
         :version revision-id
         :version_type "external_gte"))

(defn clear-parent-collections
  "Clears the embedded indexer's cached parent collections."
  [system]
  (cache/reset (get-in system [:embedded-systems :indexer :caches granule/parent-collection-cache-key])))

(defn index-granules
  "Indexes the latest revisions of the given granules of one provider. Returns the number of granules
  loaded, missing from the database, expired and failed, and the milliseconds spent on each step."
  [{:keys [db embedded-systems]} provider concept-ids]
  (let [context {:system (:indexer embedded-systems)}
        unconverted (atom 0)
        [load-ms granules] (util/time-execution
                            ;; Not the scanned revisions: Elasticsearch forgets the versions of
                            ;; deleted granules, so an older revision could bring one back.
                            (doall (concepts/get-latest-concepts db :granule provider concept-ids)))
        [convert-ms granule-docs] (util/time-execution
                                   (index-service/prepare-batch
                                    context granules
                                    {:on-error (fn [_concept] (swap! unconverted inc))}))
        docs (into (vec granule-docs)
                   (map tombstone->deleted-granule-doc)
                   (filter :deleted granules))
        [write-ms failures] (util/time-execution
                             (es/bulk-index-documents context docs es-config/gran-elastic-name))]
    {:loaded (count granules)
     :missing (- (count concept-ids) (count granules))
     ;; The indexer makes no doc for a granule whose delete time has passed.
     :expired (- (count granules) @unconverted (count (distinct (map :_id granule-docs))))
     :failed (+ @unconverted (count failures))
     :load-ms load-ms
     :convert-ms convert-ms
     :write-ms write-ms}))
