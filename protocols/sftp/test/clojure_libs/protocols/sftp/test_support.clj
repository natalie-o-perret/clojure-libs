(ns clojure-libs.protocols.sftp.test-support
  (:require [clojure.test :refer [is]]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.server :as server]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable
            PipedInputStream PipedOutputStream]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]))

(defn temporary-directory ^Path []
  (Files/createTempDirectory "clojure-sftp-test-" (make-array FileAttribute 0)))

(defn delete-tree! [path]
  (with-open [paths (Files/walk path (make-array java.nio.file.FileVisitOption 0))]
    (doseq [path (reverse (sort-by #(.getNameCount ^Path %) (iterator-seq (.iterator paths))))]
      (Files/deleteIfExists path))))

(defmacro with-directory [[binding] & body]
  `(let [~binding (temporary-directory)]
     (try ~@body (finally (delete-tree! ~binding)))))

(defn pipe-pair []
  (let [left-in (PipedInputStream. 65536) right-in (PipedInputStream. 65536)]
    [{:in left-in :out (PipedOutputStream. right-in)}
     {:in right-in :out (PipedOutputStream. left-in)}]))

(defn session!
  "Run a client and subsystem over local pipes. Check server shutdown and handles."
  [fs f]
  (let [[{server-in :in server-out :out} {client-in :in client-out :out}] (pipe-pair)
        result (promise)
        opened (atom [])
        observed (reify backend/Backend
                   (stat-path [_ path follow?] (backend/stat-path fs path follow?))
                   (open-path [_ path flags attrs]
                     (let [resource (backend/open-path fs path flags attrs)]
                       (swap! opened conj (:channel resource)) resource))
                   (open-directory [_ path] (backend/open-directory fs path))
                   (mkdir-path! [_ path attrs] (backend/mkdir-path! fs path attrs))
                   (remove-path! [_ path directory?] (backend/remove-path! fs path directory?))
                   (rename-path! [_ from to] (backend/rename-path! fs from to)))
        thread (doto (Thread. (fn []
                                (deliver result
                                         (try (server/serve! observed server-in server-out)
                                              (catch Throwable error error)))))
                 (.setDaemon true)
                 (.start))
        connection (client/connect client-in client-out)]
    (try (f connection)
         (finally
           (.close ^Closeable connection)
           (is (nil? (deref result 5000 ::timeout)) (str "Server shutdown: " (deref result 0 ::timeout)))
           (.join thread 1000)
           (is (every? #(not (.isOpen ^java.nio.channels.Channel %)) @opened)
               "Server closes abandoned file handles")))))

(defn frames [^bytes data]
  (let [in (ByteArrayInputStream. data)]
    (loop [packets []]
      (if-let [packet (wire/read-packet in)] (recur (conj packets packet)) packets))))

(defn packet-bytes [type body]
  (let [out (ByteArrayOutputStream.)]
    (wire/write-packet! out (get wire/types type type) (wire/encode body))
    (.toByteArray out)))

(defn raw-session! [fs packets]
  (let [input (ByteArrayOutputStream.)
        output (ByteArrayOutputStream.)]
    (.write input (packet-bytes :init #(wire/write-u32! % 3)))
    (doseq [[type id body] packets]
      (.write input (packet-bytes type #(do (wire/write-u32! % id) (body %)))))
    (server/serve! fs (ByteArrayInputStream. (.toByteArray input)) output)
    (frames (.toByteArray output))))

(defn status-code [packet]
  (let [input (wire/reader (:payload packet))]
    (wire/read-u32 input)
    (:code (wire/read-status input))))

(defn remote-code [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:sftp/code (ex-data error)))))
