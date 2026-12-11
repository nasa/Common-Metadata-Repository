(ns cmr.indexer.services.autocomplete
  "Provide functions to index concept"
  (:require
   [camel-snake-kebab.core :as camel-snake-kebab]
   [clj-time.core :refer [now with-time-at-start-of-day]]
   [clojure.string :as string]
   [cmr.acl.acl-fetcher :as acl-fetcher]
   [cmr.common.config :refer [defconfig]]
   [cmr.common.log :as log :refer [info error]]
   [cmr.common.util :as util :refer [defn-timed]]
   [cmr.elastic-utils.config :as es-config]
   [cmr.elastic-utils.es-helper :as es-helper]
   [cmr.indexer.indexer-util :as indexer-util]
   [cmr.indexer.data.concept-parser :as cp]
   [cmr.indexer.data.concepts.collection.collection-util :as collection-util]
   [cmr.indexer.data.concepts.collection.humanizer :as humanizer]
   [cmr.indexer.data.elasticsearch :as es]
   [cmr.indexer.data.index-set :as idx-set]
   [cmr.indexer.services.index-service :as service]
   [cmr.transmit.metadata-db :as meta-db]))

(defconfig autocomplete-suggestion-age-limit
  "Age in hours that we allow autocomplete suggestions to persist to avoid stale data."
  {:type Long
   :default 24})

(defn- keywords->elastic-docs
  "Convert hierarchical keywords to colon-separated elastic docs for indexing.
  The keywords may not be hierarchical all the way to the end - some can be skipped to the last
  keyword and may be nil."
  [index type keywords keyword-hierarchy public-collection? permitted-group-ids]
  (when (and (map? keywords)
             (pos? (count keywords)))
    (let [k-strings (->> keyword-hierarchy
                         (map #(get keywords %))
                         (util/remove-nil-tail))
          keyword-string (string/join ":" k-strings)
          keyword-value (last k-strings)
          id (-> (string/lower-case keyword-string)
                 (str "_" type)
                 hash)]
        {:_id id
         :type type
         :value keyword-value
         :fields keyword-string
         :_index index
         :contains-public-collections public-collection?
         :permitted-group-ids permitted-group-ids})))

(defn- science-keywords->elastic-docs
  "Convert hierarchical science-keywords to colon-separated elastic docs for indexing.
  Below 'term', variable may not be hierarchical - they can be skipped - and may be nil."
  [index science-keywords public-collection? permitted-group-ids]
  (let [keyword-hierarchy [:topic
                           :term
                           :variable-level-1
                           :variable-level-2
                           :variable-level-3
                           :detailed-variable]
        type "science_keywords"]
    (keywords->elastic-docs index
                            type
                            science-keywords
                            keyword-hierarchy
                            public-collection?
                            permitted-group-ids)))

(defn- platform-keywords->elastic-docs
  "Convert hierarchical platform keywords to colon-separated elastic docs for indexing.
  Below 'category', the keywords may not be hierarchical - sub-category can be skipped - and may be
  nil."
  [index platform-keywords public-collection? permitted-group-ids]
  (let [keyword-hierarchy [:basis :category :sub-category :short-name]
        type "platforms"]
    (keywords->elastic-docs index
                            type
                            platform-keywords
                            keyword-hierarchy
                            public-collection?
                            permitted-group-ids)))

(defn- suggestion-doc
  "Creates elasticsearch docs from a given humanized map"
  [index permissions key-name value-map]
  (let [values (->> value-map
                    seq
                    (remove #(string/includes? (name (key %)) "-lowercase")))
        sk-matcher (re-matcher #"science-keywords" key-name)
        platform-matcher (re-matcher #"platforms2-humanized" key-name)
        public-collection? (if (some #(= % "guest") permissions)
                             true
                             false)
        permitted-group-ids (vec (remove #(= "guest" %) permissions))]
    (cond
      (seq (re-find sk-matcher))
      (science-keywords->elastic-docs index
                                      value-map
                                      public-collection?
                                      permitted-group-ids)

      (seq (re-find platform-matcher))
      (platform-keywords->elastic-docs index
                                       value-map
                                       public-collection?
                                       permitted-group-ids)

      :else
      (map (fn [value]
             (let [v (val value)
                   type (-> key-name
                            camel-snake-kebab/->snake_case_keyword
                            (string/replace #"_humanized|:" ""))
                   id (-> (string/lower-case v)
                          (str "_" type)
                          hash)]
              {:type type
               :_id id
               :value v
               :fields v
               :_index index
               :contains-public-collections public-collection?
               :permitted-group-ids permitted-group-ids}))
           values))))

(defn- get-suggestion-docs
  "Given the humanized fields from a collection, assemble an elastic doc for each
  value available for indexing into elasticsearch"
  [index humanized-fields]
  (let [{:keys [permissions]} humanized-fields
        fields-without-permissions (dissoc humanized-fields :id :permissions)]
    (for [humanized-field fields-without-permissions
          :let [key (key humanized-field)
                key-name (-> key
                             name
                             (string/replace #"(\.humanized(_?2)?|-sn|-id)" ""))
                value-map (as-> humanized-field h
                                (val h)
                                (map util/remove-nil-keys h)
                                (map #(dissoc % :priority) h))
                suggestion-docs (->> value-map
                                     (map #(suggestion-doc index permissions key-name %))
                                     (remove nil?))]]
      suggestion-docs)))

(defn- anti-value?
  "Returns whether or not the term is an anti-value. e.g. \"not applicable\" or \"not provided\".
  This is case-insensitive"
  [term]
  (let [rx (re-pattern #"(none|not (provided|applicable))")]
    (or (string/blank? term)
        (some? (re-find rx (string/lower-case term))))))

(defn anti-value-suggestion?
  "Returns whether an autocomplete suggestion has an anti-value as the :value
  See also [[anti-value?]]"
  [suggestion]
  (let [{:keys [value]} suggestion]
    (anti-value? value)))

(defn- parse-collections
  "Parses collections to UMM-C with their concept ids and the groups permitted to read them,
  skipping any that fail."
  [context acls provider-id collections]
  (keep (fn [collection]
          (try
            ;; ACLs match on the concept id and on parsed fields such as AccessConstraints.
            (let [parsed (assoc (cp/parse-concept context collection)
                                :concept-id (:concept-id collection))]
              (assoc parsed :permissions (vec (collection-util/acls->coll-permitted-group-ids
                                               acls provider-id parsed))))
            (catch Exception e
              (error (format
                      "An error occurred while parsing collection for autocomplete with concept-id [%s]: %s"
                      (:concept-id collection)
                      (.getMessage e))))))
        collections))

(defn- get-humanized-collections
  "Get the humanized fields for the passed in parsed-concept and remove the old flat platform
  since we don't support those facets anymore for autocomplete."
  [context collection]
  (dissoc (humanizer/collection-humanizers-elastic context collection) :platform-sn-humanized))

(defn- collections->suggestion-docs
  "Convert collection concept metadata to UMM-C and pull facet fields
  to be indexed as autocomplete suggestion doc"
  [context collections provider-id]
  (let [{:keys [index-names]} (idx-set/get-concept-type-index-names context)
        index (get-in index-names [:autocomplete :autocomplete])
        humanized-fields-fn (partial get-humanized-collections context)
        ;; Fetched once, outside the per collection error handling, so that a failure is retried.
        acls (acl-fetcher/get-acls context [:catalog-item])
        parsed-collections (parse-collections
                            context acls provider-id (remove :deleted collections))
        collection-permissions (map (fn [{:keys [concept-id permissions]}]
                                      {:id concept-id :permissions permissions})
                                    parsed-collections)
        humanized-fields (map humanized-fields-fn parsed-collections)
        humanized-fields-with-permissions (map merge collection-permissions humanized-fields)]
    (->> humanized-fields-with-permissions
         (map #(get-suggestion-docs index %))
         flatten
         (remove anti-value-suggestion?))))

(defn- suggestion-key
  "Identifies a suggestion; its _id is a hash of this."
  [{:keys [fields type]}]
  (str (string/lower-case fields) "_" type))

(defn- merge-suggestion
  "Merges two copies of the same suggestion."
  [a b]
  (-> a
      (update :contains-public-collections #(or % (:contains-public-collections b)))
      (update :permitted-group-ids #(vec (distinct (concat % (:permitted-group-ids b)))))))

(defn- merge-suggestions
  "Merges suggestion docs into a map of suggestion key to suggestion."
  [suggestions docs]
  (reduce (fn [m doc]
            (update m (suggestion-key doc) #(if % (merge-suggestion % doc) doc)))
          suggestions
          docs))

(def ^:private max-pending-suggestions
  "Pending suggestions are written to elastic once a provider has more than this many."
  1000)

(defn- run-time-or-today
  "The run-time, or the start of today for messages queued without one, so they share one run a day."
  [run-time]
  (or run-time (str (with-time-at-start-of-day (now)))))

(declare reindex-autocomplete-suggestions-for-provider)
(declare context provider-id run-time)
(defn-timed reindex-autocomplete-suggestions-for-provider
  "Reindex autocomplete suggestions for a given provider, stamped with the run-time shared by every
  provider in the run."
  [context provider-id run-time]
  (info "Reindexing autocomplete suggestions for provider" provider-id)
  (let [run-time (run-time-or-today run-time)
        save (fn [suggestions]
               (es/bulk-merge-autocomplete-suggestions
                context
                (map #(assoc % :modified run-time) (vals suggestions))))
        latest-collection-batches (meta-db/find-in-batches
                                   context
                                   :collection
                                   (service/determine-reindex-batch-size provider-id)
                                   {:provider-id provider-id :latest true})
        [num-indexed suggestions] (reduce
                                   (fn [[num-indexed suggestions] coll-batch]
                                     (let [suggestions (merge-suggestions
                                                        suggestions
                                                        (collections->suggestion-docs
                                                         context coll-batch provider-id))
                                           num-indexed (+ num-indexed (count coll-batch))]
                                       (if (> (count suggestions) max-pending-suggestions)
                                         (do (save suggestions) [num-indexed {}])
                                         [num-indexed suggestions])))
                                   [0 {}]
                                   latest-collection-batches)]
    (save suggestions)
    num-indexed))

(defn prune-stale-autocomplete-suggestions
  "Delete any autocomplete suggestions that were modified outside the retention period, counted
  back from the run-time."
  [context run-time]
  (let [{:keys [index-names]} (idx-set/get-concept-type-index-names context)
        index (get-in index-names [:autocomplete :autocomplete])
        concept-mapping-types (idx-set/get-concept-mapping-types context)
        mapping-type (concept-mapping-types :collection)
        ;; Rounding to the day keeps suggestions stamped with the start-of-day fallback past the
        ;; next run's prune.
        document-age (format "%s||-%dh/d"
                             (run-time-or-today run-time)
                             (autocomplete-suggestion-age-limit))]
    (info (format "Pruning autocomplete suggestions modified before %s." document-age))
    (es-helper/delete-by-query
     (indexer-util/context->conn context es-config/elastic-name)
     index
     mapping-type
     {:range {(service/query-field->elastic-field :modified :suggestion) {:lt document-age}}})))

