(ns cmr.reindexer.data.job-store
  "Defines a protocol for storing job records.")

(defprotocol JobStore
  "Functions for storing jobs, which are maps with a unique :job-id"

  (save-job
    [store job]
    "Saves a new job.")

  (get-job
    [store job-id]
    "Returns the job, or nil when it doesn't exist.")

  (find-jobs
    [store status limit]
    "Returns up to limit jobs, in no particular order. A nil status matches every job, and a nil limit
    returns all of them.")

  (update-job
    [store job-id expected changes]
    "Changes the job in one step if it still has the expected values, given as a map of field to the
    set of values allowed. Changes can have:
    * :set - map of field to its new value
    * :add - map of field to the set of strings to add to it
    * :remove - fields to remove
    Returns the changed job, or nil when it didn't have the expected values.")

  (delete-job
    [store job-id]
    "Deletes the job."))
