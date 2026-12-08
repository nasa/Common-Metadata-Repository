(ns cmr.oracle.connection
  "Contains a record definition that implements the ConcpetStore and Lifecycle protocols
  backed by an Oracle database."
  (:require
   [clj-time.coerce :as cr]
   [clojure.java.jdbc :as j]
   [cmr.common.config :refer [defconfig]]
   [cmr.common.date-time-parser :as p]
   [cmr.common.lifecycle :as lifecycle]
   [cmr.common.log :refer (info warn error)]
   [cmr.common.services.errors :as errors]
   [cmr.common.services.health-helper :as hh])
  (:import
   ;; This is required as an attempt to avoid NoClassDefFoundError occasionally during startup.
   ;; See CMR-3156
   #_{:clj-kondo/ignore [:unused-import]}
   (oracle.security.o5logon O5Logon)
   (oracle.ucp.admin UniversalConnectionPoolManagerImpl)
   (oracle.ucp.jdbc PoolDataSourceFactory)))

(defconfig shutdown-on-oracle-class-error
  "Configuration to allow enabling and disabling of the shutdown of CMR app on oracle class error"
  {:default true
   :type Boolean})

(defconfig db-max-pool-size
  "Maximum number of connections in each Oracle connection pool."
  {:default 100
   :type Long})

(defconfig db-connection-wait-timeout
  "Seconds a request waits to borrow an Oracle connection from a full pool before failing."
  {:default 600
   :type Long})

(defn db-spec
  [connection-pool-name db-url fcf-enabled ons-config user password]
  {:classname "oracle.jdbc.pool.OracleDataSource"
   :subprotocol "oracle"
   :subname db-url
   :user user
   :password password
   :connection-pool-name connection-pool-name
   :fcf-enabled fcf-enabled
   :ons-config ons-config})

(defn- db-conn-info-safe-for-logging
  "Returns the database connection info without password details"
  [oracle-store]
  (pr-str (-> oracle-store
              :spec
              (assoc :password "*****"))))

(defn health-fn
  "Returns the health status of the database by executing some sql."
  [oracle-store]
  (try
    (if (= [{:a 1M}]
           (j/query oracle-store "select 1 a from dual"))
      {:ok? true}
      {:ok? false :problem "Could not select data from database."})
    (catch Exception e
      (info "Database conn info" (db-conn-info-safe-for-logging oracle-store))
      {:ok? false :problem (.getMessage e)})
    (catch java.lang.NoClassDefFoundError e
      (if (and (shutdown-on-oracle-class-error)
               (re-matches #".*Could not initialize class oracle.security.*" (.getMessage e)))
        ;; shut down the app so that it could be restarted by puppet
        (do (error "Caught java.lang.NoClassDefFoundError" e ", shutting down...")
          (System/exit 0))
        (throw e)))))

(defn health
  "Returns the oracle health with timeout handling."
  [oracle-store]
  (hh/get-health #(health-fn oracle-store) 30000))

(defn db->oracle-conn
  "Gets an oracle connection from the outer database connection. Should be called from within as
  with-db-transaction block."
  [db]
  (if-let [proxy-conn (:connection db)]
    proxy-conn
    (errors/internal-error!
      (str "Called db->oracle-conn with connection that was not within a db transaction. "
           "It must be called from within call j/with-db-transaction"))))

(defmulti oracle-timestamp->clj-time
  "Converts oracle.sql.TIMESTAMP and related instances into a clj-time. Must be called within
  a with-db-transaction block with the connection"
  (fn [_db ot]
    (type ot)))

(defmethod oracle-timestamp->clj-time oracle.sql.TIMESTAMPTZ
  [db ^oracle.sql.TIMESTAMPTZ ot]
  (let [^java.sql.Connection conn (db->oracle-conn db)]
    (cr/from-sql-time (.timestampValue ot conn))))

(defmethod oracle-timestamp->clj-time oracle.sql.TIMESTAMP
  [_db ^oracle.sql.TIMESTAMP ot]
  (let [cal (java.util.Calendar/getInstance)]
    (.setTimeZone cal (java.util.TimeZone/getTimeZone "GMT"))
    (cr/from-sql-time (.timestampValue ot cal))))

(defn current-db-time
  "Retrieves the current time from the database as a clj-time instance."
  [oracle-store]
  (j/with-db-transaction
    [conn oracle-store]
    (->> (j/query conn "select systimestamp from dual")
         first
         :systimestamp
         (oracle-timestamp->clj-time conn))))

(defn oracle-timestamp->str-time
  "Converts oracle.sql.TIMESTAMP instance into a string representation of the time. Must be called
  within a with-db-transaction block with the connection"
  [db ot]
  (p/clj-time->date-time-str (oracle-timestamp->clj-time db ot)))

(defn pool
  [spec]
  (let [{:keys [classname
                subprotocol
                subname
                user
                password
                connection-pool-name
                fcf-enabled
                ons-config]} spec
        max-pool-size (db-max-pool-size)]
    ;; UCP only rejects a bad size on first use, after the app has started and passed health checks.
    (when-not (pos? max-pool-size)
      (throw (IllegalArgumentException.
              (str "CMR_DB_MAX_POOL_SIZE must be at least 1, got " max-pool-size))))
    (doto (PoolDataSourceFactory/getPoolDataSource)
      (.setConnectionFactoryClassName classname)
      (.setConnectionPoolName connection-pool-name)
      (.setUser user)
      (.setPassword password)
      (.setURL (str "jdbc:" subprotocol ":" subname))
      (.setMinPoolSize (int (min 5 max-pool-size)))
      (.setMaxPoolSize (int max-pool-size))
      (.setInactiveConnectionTimeout 60)
      (.setConnectionWaitTimeout (int (db-connection-wait-timeout)))
      (.setPropertyCycle 120)
      (.setFastConnectionFailoverEnabled fcf-enabled)
      (.setONSConfiguration ons-config)
      (.setAbandonedConnectionTimeout 3500)
      (.setValidateConnectionOnBorrow true)
      (.setSQLForValidateConnection "select 1 from DUAL"))))

(defrecord OracleStore
  [;; The database spec.
   spec

   ;; The database pool of connections
   datasource]

  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
  ;; CMR Component Implementation
  ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

  lifecycle/Lifecycle

  (start [this _system]
         (assoc this :datasource (pool spec)))

  (stop [this _system]

        (try
          ;; Cleanup the connection pool
          (let [pool-name (get-in this [:spec :connection-pool-name])
                ucp-manager (UniversalConnectionPoolManagerImpl/getUniversalConnectionPoolManager)]
            (.destroyConnectionPool ucp-manager pool-name))
          (catch Exception e
            (warn (str "Unable to destroy connection pool. It may not have started. Error: "
                       (.getMessage e)))))

        (dissoc this :datasource)))


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; OracleStore Constructor
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn create-db
  "Creates and returns the database connection pool."
  [spec]
  (->OracleStore spec nil))
