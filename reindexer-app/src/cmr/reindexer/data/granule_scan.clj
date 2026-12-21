(ns cmr.reindexer.data.granule-scan
  "Finds the granule revisions of a provider by walking its granule table in id windows."
  (:require
   [clojure.string :as string]
   [cmr.metadata-db.data.oracle.concept-tables :as tables]
   [cmr.oracle.sql-utils :as su]))

(defn- date-clause
  "Returns a revision date condition. The date is a literal, not a bind, so Oracle doesn't reuse
  one plan for date ranges of very different selectivity. Callers must validate it first."
  [operator date-time]
  (format "AND REVISION_DATE %s TO_TIMESTAMP_TZ('%s', 'YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM')"
          operator
          (string/replace date-time "Z" " +00:00")))

(defn- date-clauses
  [{:keys [after before]}]
  (string/join " " (remove nil? [(when after (date-clause ">=" after))
                                 (when before (date-clause "<=" before))])))

(defn- granule-table
  [provider]
  (str "METADATA_DB." (tables/get-table-name provider :granule)))

(defn find-next-id
  "Returns the smallest granule id >= min-id revised within the date range, or nil."
  [db provider min-id {:keys [after] :as date-range}]
  ;; Without after, :before is dropped so the probe stays a single primary key lookup.
  (let [sql (format "SELECT MIN(id) AS id FROM %s WHERE id >= ? %s"
                    (granule-table provider)
                    (if after (date-clauses date-range) ""))]
    (some-> (su/query db [sql min-id]) first :id long)))

(defn find-revisions
  "Returns [concept-id revision-id] for every granule revision, tombstones included, with an id in
  [start-id, end-id) and revised within the date range."
  [db provider start-id end-id date-range]
  (let [sql (format "SELECT concept_id, revision_id FROM %s WHERE id >= ? AND id < ? %s"
                    (granule-table provider)
                    (date-clauses date-range))]
    (mapv (juxt :concept_id (comp long :revision_id))
          (su/query db [sql start-id end-id]))))
