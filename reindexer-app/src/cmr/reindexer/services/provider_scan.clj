(ns cmr.reindexer.services.provider-scan
  "Reindexes a provider's granules, walking its granule table in id windows."
  (:require
   [cheshire.core :as json]
   [cmr.common.log :refer [info]]
   [cmr.common.util :as util]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.granule-scan :as granule-scan]
   [cmr.reindexer.services.granule-indexer :as granule-indexer]))

(defn- index-window
  "Indexes the granules of one window's revisions in batches. Returns the summed results of the
  batches."
  [system provider tuples]
  ;; A run can last hours, so collections updated since the last window must be read again.
  (granule-indexer/clear-parent-collections system)
  (->> (distinct (map first tuples))
       (partition-all (config/reindexer-index-batch-size))
       (map #(granule-indexer/index-granules system provider %))
       (reduce (partial merge-with +) {})))

(defn- log-event
  [event]
  (info (json/generate-string event)))

(defn reindex-provider
  "Indexes the provider's granules revised within the date range. Stops after max-windows windows
  when it is given. Returns the summed results of the windows."
  [{:keys [db] :as system} request-id {:keys [provider-id] :as provider}
   {:keys [max-windows] :as params}]
  ;; Probe for the next id only at the start and after an empty window: a dated probe is costly.
  (loop [probe-from 0
         start-id nil
         windows 0
         totals {}]
    (let [start-id (when-not (and max-windows (>= windows max-windows))
                     (or start-id (granule-scan/find-next-id db provider probe-from params)))]
      (if-not start-id
        (do
          (log-event (merge totals {:event "provider-scan-complete" :request-id request-id
                                    :provider-id provider-id :windows windows}))
          totals)
        (let [end-id (+ start-id (config/reindexer-id-range-chunk-size))
              [scan-ms tuples] (util/time-execution
                                (granule-scan/find-revisions db provider start-id end-id params))
              [index-ms results] (util/time-execution (index-window system provider tuples))
              results (merge {:revisions (count tuples) :scan-ms scan-ms :index-ms index-ms} results)]
          (log-event (merge results {:event "window-indexed" :request-id request-id
                                     :provider-id provider-id :start-id start-id}))
          (recur end-id
                 (when (seq tuples) end-id)
                 (inc windows)
                 (merge-with + totals results)))))))
