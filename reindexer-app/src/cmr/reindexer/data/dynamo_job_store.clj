(ns cmr.reindexer.data.dynamo-job-store
  "Stores job records in a DynamoDB table whose hash key is job_id."
  (:require
   [camel-snake-kebab.core :as csk]
   [clojure.string :as string]
   [cmr.common.util :as util]
   [cmr.reindexer.config :as config]
   [cmr.reindexer.data.job-store :as job-store])
  (:import
   (java.net URI)
   (java.util Map)
   (software.amazon.awssdk.regions Region)
   (software.amazon.awssdk.services.dynamodb DynamoDbClient DynamoDbClientBuilder)
   (software.amazon.awssdk.services.dynamodb.model
    AttributeValue AttributeValue$Type ConditionalCheckFailedException DeleteItemRequest
    GetItemRequest PutItemRequest ReturnValue ScanRequest UpdateItemRequest)))

(defn- ->attribute-value
  ^AttributeValue [value]
  (cond
    (string? value) (AttributeValue/fromS value)
    (number? value) (AttributeValue/fromN (str value))
    (set? value) (AttributeValue/fromSs (vec value))
    (sequential? value) (AttributeValue/fromL (mapv ->attribute-value value))
    :else (throw (IllegalArgumentException. (str "Can't store " (pr-str value))))))

(defn- attribute-value->value
  [^AttributeValue value]
  (condp = (.type value)
    AttributeValue$Type/S (.s value)
    AttributeValue$Type/N (parse-long (.n value))
    AttributeValue$Type/SS (set (.ss value))
    AttributeValue$Type/L (mapv attribute-value->value (.l value))))

(defn- job->item
  ^Map [job]
  (into {} (for [[field value] job]
             [(csk/->snake_case_string field) (->attribute-value value)])))

(defn- item->job
  [^Map item]
  (into {} (for [[attribute value] item]
             [(csk/->kebab-case-keyword attribute) (attribute-value->value value)])))

(defn- job-key
  ^Map [job-id]
  (job->item {:job-id job-id}))

(defn- update-expressions
  "Returns the DynamoDB expressions, with their attribute names and values, that check for the expected
  values and make the changes."
  [expected {fields-to-set :set fields-to-add :add fields-to-remove :remove}]
  (let [attribute csk/->snake_case_string
        attribute-name #(str "#" (attribute %))
        set-value #(str ":set_" (attribute %))
        add-value #(str ":add_" (attribute %))
        expected-values (for [[field values] expected]
                          [field (map-indexed (fn [i value] [(format ":is_%s_%d" (attribute field) i) value])
                                              values)])
        clause (fn [keyword-name parts]
                 (when (seq parts)
                   (str keyword-name " " (string/join ", " parts))))]
    {:update (string/join
              " " (remove nil? [(clause "SET" (for [field (keys fields-to-set)]
                                                (str (attribute-name field) " = " (set-value field))))
                                (clause "ADD" (for [field (keys fields-to-add)]
                                                (str (attribute-name field) " " (add-value field))))
                                (clause "REMOVE" (map attribute-name fields-to-remove))]))
     :condition (string/join
                 " AND " (for [[field placeholders] expected-values]
                           (format "%s IN (%s)" (attribute-name field)
                                   (string/join ", " (map first placeholders)))))
     :names (into {} (map (juxt attribute-name attribute))
                  (concat (keys expected) (keys fields-to-set) (keys fields-to-add) fields-to-remove))
     :values (merge (into {} (mapcat second) expected-values)
                    (update-keys (or fields-to-set {}) set-value)
                    (update-keys (or fields-to-add {}) add-value))}))

(defrecord DynamoJobStore [^DynamoDbClient client ^String table]
  job-store/JobStore
  (save-job
    [_ job]
    (let [^PutItemRequest request (-> (PutItemRequest/builder)
                                      (.tableName table)
                                      (.item (job->item job))
                                      (.build))]
      (.putItem client request)
      nil))

  (get-job
    [_ job-id]
    (let [^GetItemRequest request (-> (GetItemRequest/builder)
                                      (.tableName table)
                                      (.key (job-key job-id))
                                      (.consistentRead true)
                                      (.build))
          response (.getItem client request)]
      (when (.hasItem response)
        (item->job (.item response)))))

  (find-jobs
    [_ status limit]
    (let [builder (-> (ScanRequest/builder)
                      (.tableName table)
                      (.consistentRead true))
          _ (when status
              (-> builder
                  (.filterExpression "#status = :status")
                  (.expressionAttributeNames {"#status" "status"})
                  (.expressionAttributeValues {":status" (->attribute-value status)})))
          ^ScanRequest request (.build builder)
          ;; Pages are only read as the lazy sequence needs them.
          jobs (map item->job (.items (.scanPaginator client request)))]
      (doall (if limit (take limit jobs) jobs))))

  (update-job
    [_ job-id expected changes]
    (let [{:keys [condition names values] update-expression :update} (update-expressions expected changes)
          ^UpdateItemRequest request (-> (UpdateItemRequest/builder)
                                         (.tableName table)
                                         (.key (job-key job-id))
                                         (.updateExpression update-expression)
                                         (.conditionExpression condition)
                                         (.expressionAttributeNames names)
                                         (.expressionAttributeValues
                                          (util/map-values ->attribute-value values))
                                         (.returnValues ReturnValue/ALL_NEW)
                                         (.build))]
      (try
        (item->job (.attributes (.updateItem client request)))
        (catch ConditionalCheckFailedException _
          nil))))

  (delete-job
    [_ job-id]
    (let [^DeleteItemRequest request (-> (DeleteItemRequest/builder)
                                         (.tableName table)
                                         (.key (job-key job-id))
                                         (.build))]
      (.deleteItem client request)
      nil)))

(defn create-job-store
  []
  (let [^DynamoDbClientBuilder builder (.region (DynamoDbClient/builder) Region/US_EAST_1)]
    (when-let [endpoint (config/reindexer-dynamodb-endpoint)]
      (.endpointOverride builder (URI/create endpoint)))
    (->DynamoJobStore (.build builder) (config/reindexer-job-table))))
