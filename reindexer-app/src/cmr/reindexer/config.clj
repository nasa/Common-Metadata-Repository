(ns cmr.reindexer.config
  "Contains the reindexer's configuration."
  (:require
   [cmr.common.config :refer [defconfig]]))

(declare log-level)
(defconfig log-level
  "App logging level"
  {:default "info"})

(declare reindexer-index-batch-size)
(defconfig reindexer-index-batch-size
  "Number of granules loaded from the database and written to Elasticsearch at a time."
  {:default 100
   :type Long})

(declare reindexer-id-range-chunk-size)
(defconfig reindexer-id-range-chunk-size
  "Number of granule table ids covered by each window of a provider scan."
  {:default 20000
   :type Long})
