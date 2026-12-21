(ns cmr.reindexer.runner
  "Entry point for the application. Defines a main method that accepts arguments."
  (:require
   [cmr.common-app.app-events :as events]
   [cmr.common.config :as cfg]
   [cmr.common.log :refer [info]]
   [cmr.reindexer.system :as system])
  (:gen-class))

(defn -main
  "Starts the App."
  [& _args]
  (let [system (system/start (system/create-system))]
    (info "Running reindexer...")
    (cfg/check-env-vars)
    (events/stop-on-exit-hook (:instance-name system) #(system/stop system))))
