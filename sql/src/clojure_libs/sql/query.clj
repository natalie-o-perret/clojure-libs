(ns clojure-libs.sql.query
  "Parameterised JDBC queries and transactions, without connection pool ownership."
  (:require [clojure-libs.sql.scan :as scan])
  (:import [java.sql Connection DriverManager PreparedStatement Statement]
           [javax.sql DataSource]))

(defn- call-with-connection [source f]
  (if (instance? Connection source)
    (f source)
    (with-open [connection (cond
                             (instance? DataSource source) (.getConnection ^DataSource source)
                             (string? source) (DriverManager/getConnection ^String source)
                             :else (throw (IllegalArgumentException.
                                           "Expected a Connection, DataSource, or JDBC URL")))]
      (f connection))))

(defn- prepare ^PreparedStatement [^Connection connection sql-params return-keys?]
  (when-not (and (vector? sql-params) (string? (first sql-params)))
    (throw (IllegalArgumentException. "Expected [sql & parameters]")))
  (let [statement (.prepareStatement connection ^String (first sql-params)
                                     (int (if return-keys?
                                            Statement/RETURN_GENERATED_KEYS
                                            Statement/NO_GENERATED_KEYS)))]
    (try
      (doseq [[index value] (map-indexed vector (rest sql-params))]
        (.setObject statement (int (inc index)) value))
      statement
      (catch Throwable error
        (try (.close statement) (catch Throwable close-error (.addSuppressed error close-error)))
        (throw error)))))

(defn query
  "Return a reducible cursor. Each reduction opens and closes its own statement and rows.
  Closes on reduced, mapper/reducer exceptions, and JDBC errors. Does not expose a lazy seq."
  [source bindings sql-params]
  (reify clojure.lang.IReduceInit
    (reduce [_ f initial]
      (call-with-connection
       source
       (fn [connection]
         (with-open [statement (prepare connection sql-params false)
                     rows (.executeQuery statement)]
           (let [read-row (scan/row-reader bindings rows)]
             (loop [acc initial]
               (if (.next rows)
                 (let [next-acc (f acc (read-row))]
                   (if (reduced? next-acc) @next-acc (recur next-acc)))
                 acc)))))))))

(defn query-all
  "Materialise all mapped rows. SQL and conversion errors propagate to the caller."
  [source bindings sql-params]
  (into [] (query source bindings sql-params)))

(defn query-one
  "Return the first mapped row, or nil when absent. Always closes the cursor."
  [source bindings sql-params]
  (reduce (fn [_ row] (reduced row)) nil (query source bindings sql-params)))

(defn exec!
  "Execute DDL or a parameterised update. Return {:update-count n}.
  With {:return-keys? true}, also return driver-generated keys as vectors of JDBC values."
  ([source sql-params] (exec! source sql-params {}))
  ([source sql-params {:keys [return-keys?]}]
   (call-with-connection
    source
    (fn [connection]
      (with-open [statement (prepare connection sql-params return-keys?)]
        (let [result {:update-count (.executeUpdate statement)}]
          (if return-keys?
            (with-open [rows (.getGeneratedKeys statement)]
              (let [n (.getColumnCount (.getMetaData rows))]
                (assoc result :generated-keys
                       (loop [keys []]
                         (if (.next rows)
                           (recur (conj keys (mapv #(.getObject rows (int %)) (range 1 (inc n)))))
                           keys)))))
            result)))))))

(defn with-transaction
  "Call f with a JDBC connection. Commit on success and roll back on exceptions.
  :rollback? recognises an application's error Result and returns it unchanged after rollback.
  Existing transactions are rejected rather than committed accidentally."
  ([source f] (with-transaction source f {}))
  ([source f {:keys [rollback?] :or {rollback? (constantly false)}}]
   (call-with-connection
    source
    (fn [^Connection connection]
      (when-not (.getAutoCommit connection)
        (throw (IllegalStateException. "Nested transactions are not supported")))
      (.setAutoCommit connection false)
      (let [failure (volatile! nil)
            finished? (volatile! false)]
        (try
          (let [result (f connection)]
            (if (rollback? result) (.rollback connection) (.commit connection))
            (vreset! finished? true)
            result)
          (catch Throwable error
            (vreset! failure error)
            (try (.rollback connection)
                 (vreset! finished? true)
                 (catch Throwable rollback-error (.addSuppressed error rollback-error)))
            (throw error))
          (finally
            ;; Enabling auto-commit after a failed rollback can commit the failed operation.
            (when @finished?
              (try (.setAutoCommit connection true)
                   (catch Throwable restore-error
                     (if-let [error @failure]
                       (.addSuppressed ^Throwable error restore-error)
                       (throw restore-error))))))))))))
