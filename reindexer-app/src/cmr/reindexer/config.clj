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
  "Number of concepts loaded from the database and written to Elasticsearch at a time."
  {:default 500
   :type Long})

(declare reindexer-id-range-chunk-size)
(defconfig reindexer-id-range-chunk-size
  "Number of granule table ids covered by each window of a provider scan."
  {:default 20000
   :type Long})

(declare reindexer-page-size)
(defconfig reindexer-page-size
  "Number of rows in each page of a collection's granules or of a concept type."
  {:default 1000
   :type Long})

(declare reindexer-rate-per-minute)
(defconfig reindexer-rate-per-minute
  "Most concepts a task indexes per minute, over all its jobs. The default is just above the fastest
  rate measured in the workload environment."
  {:default 200000
   :type Long})

(declare reindexer-lease-minutes)
(defconfig reindexer-lease-minutes
  "Age at which a running job's heartbeat counts as abandoned, so another task takes the job over."
  {:default 5
   :type Long})

(declare reindexer-allow-yellow-elastic)
(defconfig reindexer-allow-yellow-elastic
  "Whether to index while an Elasticsearch cluster is yellow. Meant for single node clusters, which are
  never green."
  {:default false
   :type Boolean})

(declare reindexer-job-table)
(defconfig reindexer-job-table
  "DynamoDB table that holds the job records."
  {:default "cmr-reindexer-jobs"})

(declare reindexer-dynamodb-endpoint)
(defconfig reindexer-dynamodb-endpoint
  "URL of a local DynamoDB. AWS is used when it isn't set."
  {:default nil})
