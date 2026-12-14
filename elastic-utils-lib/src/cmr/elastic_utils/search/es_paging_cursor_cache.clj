(ns cmr.elastic-utils.search.es-paging-cursor-cache
  "Remembers where deep pages of search results end, so that a request for the next page by page number
   or offset can start there.

   To find a page by its offset, every shard has to rank all the results up to the end of the page.
   Starting after the sort values of the last result on the previous page avoids that. The sort values
   are saved for a short time, since they are only useful to clients that are requesting one page after
   another. If they aren't found then the page is found by its offset."
  (:require
   [cheshire.core :as json]
   [cmr.common.cache :as cache]
   [cmr.common.config :refer [defconfig]]
   [cmr.common.log :refer [warn]]
   [cmr.redis-utils.config :as redis-config]
   [cmr.redis-utils.redis-cache :as redis-cache])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)
   (java.util HexFormat)))

(def paging-cursor-cache-key
  "Key for the paging cursor cache in the system cache map."
  :paging-cursor-cache)

(declare paging-cursor-cache-ttl)
(defconfig paging-cursor-cache-ttl
  "Time in seconds that the end of a page is remembered."
  {:default 120 :type Long})

(declare paging-cursor-min-offset)
(defconfig paging-cursor-min-offset
  "The offset of the first page that can start at the remembered end of the previous page."
  {:default 10000 :type Long})

(defn create-cache
  "Returns a cache backed by Redis, so that each page can be requested from a different instance."
  []
  (redis-cache/create-redis-cache {:ttl (paging-cursor-cache-ttl)
                                   :read-connection (redis-config/redis-read-conn-opts)
                                   :primary-connection (redis-config/redis-conn-opts)}))

(def ^:private concept-types-with-unique-sort
  "The concept types whose sort always ends with fields that are unique to a result. Results with the
  same sort values as the end of a page would be skipped for other concept types."
  #{:granule :collection})

(defn- sha-256
  "Returns the SHA-256 digest of a string."
  [^String s]
  (.formatHex (HexFormat/of)
              (.digest (MessageDigest/getInstance "SHA-256")
                       (.getBytes s StandardCharsets/UTF_8))))

(defn search-id
  "Returns an identifier shared by all pages of the same search, or nil if its pages are not requested
  by offset. The elastic query must include ACLs, so that users with different permissions don't share
  an identifier."
  [query index-name elastic-query sort-params]
  (let [{:keys [concept-type page-size offset search-after scroll scroll-id]} query]
    (when (and (contains? concept-types-with-unique-sort concept-type)
               (number? page-size)
               (pos? page-size)
               (number? offset)
               (not (or search-after scroll scroll-id))
               ;; Scores can be different each time a search is performed.
               (not-any? #(contains? % :_score) sort-params)
               (>= (+ offset page-size) (paging-cursor-min-offset)))
      (sha-256 (json/generate-string [index-name elastic-query sort-params])))))

(defn- with-cache
  "Calls f with the cache. Returns nil if there is no cache or it fails, since searches work without it."
  [context f]
  (when-let [cursor-cache (cache/context->cache context paging-cursor-cache-key)]
    (try
      (f cursor-cache)
      (catch Exception e
        (warn "Could not use the paging cursor cache:" (.getMessage e))
        nil))))

(defn start-at-cursor
  "Returns the query changed to start at the end of the previous page if it is remembered. Otherwise
  returns the query unchanged."
  [context search-id query]
  (let [offset (:offset query)
        cursor (when (and search-id (>= offset (paging-cursor-min-offset)))
                 (with-cache context #(cache/get-value % [search-id offset])))]
    (if cursor
      (assoc query :offset 0 :search-after cursor)
      query)))

(defn save-cursor
  "Remembers where the page in the Elasticsearch response ends. The query is the original one."
  [context search-id query response]
  (let [{:keys [page-size offset]} query
        hits (get-in response [:hits :hits])]
    (when (and search-id
               (= page-size (count hits))
               ;; The page may not contain the right results if any shards are missing.
               (not (:timed_out response))
               (zero? (get-in response [:_shards :failed] 0)))
      (with-cache context #(cache/set-value % [search-id (+ offset page-size)] (:sort (last hits)))))))
