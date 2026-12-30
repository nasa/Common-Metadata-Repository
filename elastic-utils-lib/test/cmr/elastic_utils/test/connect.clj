(ns cmr.elastic-utils.test.connect
  "Tests for the cmr.elastic-utils.connect namespace"
  (:require
   [clj-http.client :as http]
   [clojure.test :refer [deftest is]]
   [cmr.elastic-utils.connect :as connect])
  (:import
   (com.sun.net.httpserver HttpHandler HttpServer)
   (java.net InetAddress InetSocketAddress)))

(deftest connection-reuse-test
  (let [client-ports (atom [])
        server (doto (HttpServer/create (InetSocketAddress. (InetAddress/getLoopbackAddress) 0) 0)
                 (.createContext "/" (reify HttpHandler
                                       (handle [_ exchange]
                                         (swap! client-ports conj (.getPort (.getRemoteAddress exchange)))
                                         (.sendResponseHeaders exchange 200 -1)
                                         (.close exchange))))
                 .start)]
    (try
      (let [{:keys [uri http-opts]} (connect/try-connect {:host "localhost"
                                                          :port (.getPort (.getAddress server))})]
        (dotimes [_ 3]
          (http/get uri http-opts))
        (is (= 3 (count @client-ports)))
        (is (= 1 (count (distinct @client-ports)))))
      (finally
        (.stop server 0)))))
