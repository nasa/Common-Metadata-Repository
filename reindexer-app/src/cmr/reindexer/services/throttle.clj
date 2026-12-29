(ns cmr.reindexer.services.throttle
  "Limits how many concepts a task indexes per minute, over all its jobs.")

(defn create-throttle
  [rate-per-minute]
  ;; :owed is the number of concepts let through that the rate doesn't cover yet.
  (atom {:rate-per-minute rate-per-minute
         :owed 0.0
         :updated-at 0}))

(defn get-rate
  [throttle]
  (:rate-per-minute @throttle))

(defn- settle
  "Reduces what is owed by the time that has passed."
  [{:keys [rate-per-minute owed updated-at] :as state} now-ms]
  (assoc state
         :updated-at now-ms
         :owed (max 0.0 (- owed (* rate-per-minute (/ (- now-ms updated-at) 60000.0))))))

(defn set-rate
  "Changes the rate. It also applies to a batch that is already waiting."
  [throttle rate-per-minute now-ms]
  (swap! throttle #(assoc (settle % now-ms) :rate-per-minute rate-per-minute)))

(defn request
  "Returns 0 and counts n concepts against the rate if nothing is owed. Otherwise returns the
  milliseconds to wait before asking again."
  [throttle n now-ms]
  (let [[before _] (swap-vals! throttle (fn [state]
                                          (let [{:keys [owed] :as settled} (settle state now-ms)]
                                            (if (zero? owed)
                                              (assoc settled :owed (double n))
                                              settled))))
        {:keys [owed rate-per-minute]} (settle before now-ms)]
    (long (Math/ceil (* 60000 (/ owed rate-per-minute))))))
