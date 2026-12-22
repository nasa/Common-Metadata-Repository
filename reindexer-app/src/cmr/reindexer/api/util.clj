(ns cmr.reindexer.api.util
  "Helpers shared by the API namespaces."
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [cmr.common-app.api.routes :as common-routes]
   [cmr.common.services.errors :as errors]
   [cmr.common.util :as util]))

(defn json-response
  "Returns a JSON response, with the keys of the body in snake case."
  [status body]
  {:status status
   :headers {common-routes/CONTENT_TYPE_HEADER "application/json; charset=utf-8"}
   :body (json/generate-string (util/map-keys->snake_case body))})

(defn bad-request
  [message]
  (errors/throw-service-error :bad-request message))

(defn read-body
  "Returns the JSON object in the request body, or throws a 400."
  [{:keys [body]}]
  (let [parsed (try
                 (json/parse-string (slurp body) true)
                 (catch Exception _ nil))]
    (if (map? parsed)
      parsed
      (bad-request "The request body must be a JSON object"))))

(defn get-param
  "Returns the value of a query parameter, or nil when it is absent or blank."
  [params param-key]
  (let [value (get params param-key)]
    (when (sequential? value)
      (bad-request (format "%s must be given only once" (name param-key))))
    (when-not (string/blank? value)
      value)))
