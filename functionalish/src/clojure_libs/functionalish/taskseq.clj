(ns clojure-libs.functionalish.taskseq
  "Synchronous, reusable, fallible push sequences. A source is (fn [token yield!] error-or-nil)."
  (:refer-clojure :exclude [take])
  (:import [java.time Duration Instant]
           [java.util.concurrent CancellationException TimeoutException]))

(defn- nano-time [] (System/nanoTime))

(defn cancellation-token
  "Create a token, optionally with an Instant deadline or a Duration timeout from now."
  ([] (atom nil))
  ([deadline]
   (let [started (nano-time)
         ^Duration timeout (cond
                             (instance? Instant deadline) (Duration/between (Instant/now) deadline)
                             (instance? Duration deadline) deadline
                             :else (throw (IllegalArgumentException.
                                           "taskseq: deadline must be an Instant or Duration")))
         ;; Duration.toNanos overflows for distant deadlines.
         timeout-nanos (max 0 (+' (*' (.getSeconds timeout) 1000000000) (.getNano timeout)))]
     (atom nil :meta {::started started
                      ::timeout-nanos timeout-nanos
                      ::deadline-cause (TimeoutException. "taskseq: deadline exceeded")}))))

(defn cancellation-cause
  "Observe cancellation or expiry. The first recorded cause is retained by identity."
  [token]
  (when token
    (or @token
        (let [{::keys [started timeout-nanos deadline-cause]} (meta token)]
          (when (and deadline-cause
                     (>= (unchecked-subtract (long (nano-time)) (long started)) timeout-nanos))
            (compare-and-set! token nil deadline-cause)
            @token)))))

(defn cancel!
  "Cancel once, checking expiry first. An optional Throwable records the original reason."
  ([token] (cancel! token (CancellationException. "taskseq: cancelled")))
  ([token cause]
   (when-not (instance? Throwable cause)
     (throw (IllegalArgumentException. "taskseq: cancellation cause must be a Throwable")))
   (or (cancellation-cause token)
       (do (compare-and-set! token nil cause)
           @token))))

(defn check-cancelled! [token]
  (when-let [cause (cancellation-cause token)] (throw cause)))

(defn error-causes
  "Original errors in a joined error. Returns [] for nil."
  [error]
  (if error (or (::errors (ex-data error)) [error]) []))

(defn- join-errors [token & errors]
  (let [errors (vec (distinct (mapcat error-causes
                                      (concat errors [(cancellation-cause token)]))))]
    (case (count errors)
      0 nil
      1 (first errors)
      (let [joined (ex-info "taskseq: multiple errors" {::errors errors} (first errors))]
        (doseq [error (rest errors)] (.addSuppressed joined error))
        joined))))

(defn- run-source [source token yield!]
  (if-let [cause (cancellation-cause token)] cause
          (let [operation-error (volatile! nil)
                stopped? (volatile! false)
                upstream-error
                (try
                  (let [error
                        (source token
                                (fn [value]
                                  (if (or @stopped? (cancellation-cause token))
                                    false
                                    (try
                                      (let [continue? (and (yield! value)
                                                           (not (cancellation-cause token)))]
                                        (when-not continue? (vreset! stopped? true))
                                        (boolean continue?))
                                      (catch InterruptedException e
                                        (.interrupt (Thread/currentThread))
                                        (vreset! operation-error e)
                                        (vreset! stopped? true)
                                        false)
                                      (catch Exception e
                                        (vreset! operation-error e)
                                        (vreset! stopped? true)
                                        false)))))]
                    (when (and (some? error) (not (instance? Throwable error)))
                      (throw (IllegalArgumentException. "taskseq: source must return nil or a Throwable")))
                    error)
                  (catch InterruptedException e
                    (.interrupt (Thread/currentThread))
                    e)
                  (catch Exception e e))]
            (join-errors token @operation-error upstream-error))))

(defn from-seq
  "Lift a seqable value. No workers start. Chunked inputs retain their own read-ahead."
  [items]
  (fn [token yield!]
    (if-let [cause (cancellation-cause token)] cause
            (loop [xs (seq items)]
              (cond (cancellation-cause token) (cancellation-cause token)
                    (nil? xs) nil
                    (and (yield! (first xs)) (not (cancellation-cause token)))
                    (recur (next xs))
                    :else (cancellation-cause token))))))

(defn map-async
  "Map sequentially with (f token value). Throw an exception to fail."
  [source f]
  (fn [token yield!]
    (run-source source token
                (fn [value]
                  (let [mapped (f token value)]
                    (and (not (cancellation-cause token)) (yield! mapped)))))))

(defn filter-async [source pred]
  (fn [token yield!]
    (run-source source token
                (fn [value]
                  (let [keep? (pred token value)]
                    (and (not (cancellation-cause token))
                         (or (not keep?) (yield! value))))))))

(defn take [source n]
  (fn [token yield!]
    (if (pos? n)
      (let [remaining (volatile! n)]
        (run-source source token
                    (fn [value]
                      (vswap! remaining dec)
                      (and (yield! value) (pos? @remaining)))))
      (cancellation-cause token))))

(defn for-each
  "Call (f token value) until completion, error or cancellation. Returns Throwable or nil."
  ([source f] (for-each source nil f))
  ([source token f]
   (run-source source token (fn [value] (f token value) true))))

(defn to-vector
  "Return {:values [...], :error Throwable-or-nil}, preserving values before failure."
  ([source] (to-vector source nil))
  ([source token]
   (let [values (volatile! [])
         error (for-each source token (fn [_ value] (vswap! values conj value)))]
     {:values @values :error error})))
