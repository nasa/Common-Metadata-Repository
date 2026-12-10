(ns cmr.search.services.autocomplete-service
  "Service for autocomplete functionality"
  (:require
    [cmr.acl.core :as acl-core]
    [cmr.elastic-utils.search.es-group-query-conditions :as gc]
    [cmr.elastic-utils.search.query-execution :as qe]
    [cmr.common.services.search.query-model :as qm]))

(def public-collections-condition
  (qm/boolean-condition :contains-public-collections true))

(defn- permission-condition
  "Suggestions from public collections, plus those permitted to one of the user's sids."
  [sids]
  (if-let [group-sids (->> sids (map name) (remove #{"guest"}) seq)]
    (gc/or-conds [public-collections-condition
                  (qm/string-conditions :permitted-group-ids group-sids true)])
    public-collections-condition))

(defmethod qe/add-acl-conditions-to-query :autocomplete
  [context query]
  (update query :condition
          #(gc/and-conds [% (permission-condition (acl-core/context->sids context))])))

(defn- build-autocomplete-condition
  "Matches the term, limited to the given types if any."
  [term types]
  (let [root (gc/or-conds [(qm/match :value term)
                           (qm/multi-match :phrase_prefix
                                           ["value" "value._2gram" "value._3gram"]
                                           term)])]
    (if (seq types)
      (gc/and-conds [root (gc/or-conds (map #(qm/text-condition :type %) types))])
      root)))

(defn autocomplete
  "Execute elasticsearch query to get autocomplete suggestions"
  [context term types opts]
  (let [query (qm/query {:concept-type :autocomplete
                         :page-size (:page-size opts)
                         :offset (:offset opts)
                         :condition (build-autocomplete-condition term types)
                         :result-fields [:type :value :fields]})]
    (qe/execute-query context query)))
