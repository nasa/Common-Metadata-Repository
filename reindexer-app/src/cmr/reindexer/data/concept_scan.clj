(ns cmr.reindexer.data.concept-scan
  "Finds the concepts to reindex, one window or page at a time."
  (:require
   [clojure.string :as string]
   [cmr.metadata-db.data.oracle.concept-tables :as tables]
   [cmr.oracle.sql-utils :as su]))

(def ^:private timestamp-format
  "YYYY-MM-DD\"T\"HH24:MI:SS TZH:TZM")

(defn- oracle-timestamp
  [date-time]
  (string/replace date-time "Z" " +00:00"))

(defn- date-clause
  "Returns a revision date condition. The date is a literal, not a bind, so Oracle doesn't reuse
  one plan for date ranges of very different selectivity. Callers must validate it first."
  [operator date-time]
  (format "AND REVISION_DATE %s TO_TIMESTAMP_TZ('%s', '%s')"
          operator (oracle-timestamp date-time) timestamp-format))

(defn- date-clauses
  [{:keys [after before]}]
  (string/join " " (remove nil? [(when after (date-clause ">=" after))
                                 (when before (date-clause "<=" before))])))

(defn- table-name
  [provider concept-type]
  (str "METADATA_DB." (if (= :generic concept-type)
                        "cmr_generic_documents"
                        (tables/get-table-name provider concept-type))))

(defn find-next-id
  "Returns the smallest granule id >= min-id revised within the date range, or nil."
  [db provider min-id {:keys [after] :as date-range}]
  ;; Without after, :before is dropped so the probe stays a single primary key lookup.
  (let [sql (format "SELECT MIN(id) AS id FROM %s WHERE id >= ? %s"
                    (table-name provider :granule)
                    (if after (date-clauses date-range) ""))]
    (some-> (su/query db [sql min-id]) first :id long)))

(defn find-granules-in-window
  "Returns the concept id of every granule revision, tombstones included, with an id in
  [start-id, end-id) and revised within the date range."
  [db provider start-id end-id date-range]
  (let [sql (format "SELECT concept_id, revision_id FROM %s WHERE id >= ? AND id < ? %s"
                    (table-name provider :granule)
                    (date-clauses date-range))]
    (mapv :concept_id (su/query db [sql start-id end-id]))))

(defn- find-page
  "Runs the query for a page's concept ids, then the one for the concepts between start-after and the
  last of them. Returns those :concept-ids and the :last-id, or nil after the last page."
  [db page-query concepts-query]
  (when-let [last-id (:concept_id (last (su/query db page-query)))]
    {:last-id last-id
     :concept-ids (mapv :concept_id (su/query db (concepts-query last-id)))}))

(defn find-collection-granules
  "Returns a page of the collection's granules revised within the date range, tombstones included.
  The dates only apply to the granules returned, so a page can be empty."
  [db provider collection-id start-after page-size date-range]
  (let [table (table-name provider :granule)
        after-clause (if start-after "AND concept_id > ?" "")
        after-params (when start-after [start-after])]
    (find-page
     db
     ;; Ordered like the index on (parent_collection_id, concept_id, revision_id), so Oracle stops after
     ;; page-size entries instead of sorting the whole collection.
     (into [(format "SELECT concept_id FROM %s WHERE parent_collection_id = '%s' %s ORDER BY concept_id, revision_id FETCH FIRST %d ROWS ONLY"
                    table collection-id after-clause page-size)]
           after-params)
     (fn [last-id]
       ;; deleted IN (0, 1) is always true, but it lets Oracle seek the index on
       ;; (parent_collection_id, deleted, concept_id) by the page's concept ids.
       (into [(format "SELECT concept_id, MAX(revision_id) AS revision_id, MAX(deleted) KEEP (DENSE_RANK LAST ORDER BY revision_id) AS deleted FROM %s WHERE parent_collection_id = '%s' AND deleted IN (0, 1) AND concept_id <= ? %s %s GROUP BY concept_id ORDER BY concept_id"
                      table collection-id after-clause (date-clauses date-range))
              last-id]
             after-params)))))

(def ^:private concept-type->id-pattern
  "Generic concepts share a table. Their concept id prefix is indexed; the schema column isn't."
  {:data-quality-summary "DQS%"
   :order-option "OO%"
   :grid "GRD%"
   :citation "CIT%"
   :visualization "VIS%"})

(defn find-concepts
  "Returns a page of the concepts of a type that weren't deleted before the given date. The provider is
  only needed for collections, which have a table for each one."
  [db provider concept-type start-after page-size before]
  (let [table (table-name provider concept-type)
        id-pattern (concept-type->id-pattern concept-type)
        conditions (remove nil? [(when start-after ["concept_id > ?" start-after])
                                 (when id-pattern ["concept_id LIKE ?" id-pattern])
                                 ;; Small providers share one table.
                                 (when (:small provider) ["provider_id = ?" (:provider-id provider)])])
        where-clause (fn [conditions]
                       (if (seq conditions)
                         (str "WHERE " (string/join " AND " (map first conditions)))
                         ""))]
    (find-page
     db
     ;; One query would aggregate the whole table before FETCH FIRST could apply.
     (into [(format "SELECT DISTINCT concept_id FROM %s %s ORDER BY concept_id FETCH FIRST %d ROWS ONLY"
                    table (where-clause conditions) page-size)]
           (map second conditions))
     (fn [last-id]
       (let [conditions (concat conditions
                                [["concept_id <= ?" last-id]
                                 [(format "REVISION_DATE <= TO_TIMESTAMP_TZ(?, '%s')" timestamp-format)
                                  (oracle-timestamp before)]])]
         (into [(format "SELECT concept_id, MAX(revision_id) AS revision_id FROM %s %s GROUP BY concept_id HAVING MAX(deleted) KEEP (DENSE_RANK LAST ORDER BY revision_id) = 0 ORDER BY concept_id"
                        table (where-clause conditions))]
               (map second conditions)))))))
