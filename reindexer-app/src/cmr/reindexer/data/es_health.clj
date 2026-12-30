(ns cmr.reindexer.data.es-health
  "Reads the health of the Elasticsearch clusters."
  (:require
   [clj-http.client :as client]
   [cmr.common.log :refer [warn]]
   [cmr.reindexer.config :as config]))

(def ^:private cache-ms
  "How long a result is reused, so several jobs don't each ask Elasticsearch."
  10000)

(def ^:private timeout-ms 5000)

(defn- cluster-status
  "Returns green, yellow or red, or nil when the cluster can't be reached."
  [{{:keys [uri http-opts]} :conn}]
  (try
    (get-in (client/get (str uri "/_cluster/health")
                        (merge http-opts {:as :json
                                          :socket-timeout timeout-ms
                                          :connection-timeout timeout-ms}))
            [:body :status])
    (catch Exception e
      (warn (format "Unable to get the health of %s: %s" uri (.getMessage e)))
      nil)))

(defn get-health
  "Returns the status of both clusters."
  [{:keys [es-health embedded-systems]}]
  (let [now (System/currentTimeMillis)
        {:keys [health checked-at]} @es-health]
    (if (and health (< (- now checked-at) cache-ms))
      health
      (let [{:keys [elastic gran-elastic]} (:indexer embedded-systems)
            health {:collections (cluster-status elastic)
                    :granules (cluster-status gran-elastic)}]
        (reset! es-health {:health health :checked-at (System/currentTimeMillis)})
        health))))

(defn green?
  [health]
  (every? #{"green"} (vals health)))

(defn ready?
  "Returns true if the clusters are healthy enough to index."
  [health]
  (or (green? health)
      (and (config/reindexer-allow-yellow-elastic)
           (every? #{"green" "yellow"} (vals health)))))
