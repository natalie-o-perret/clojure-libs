(ns clojure-libs.protocols.sftp.main
  "Standalone stdin/stdout subsystem, not an SSH daemon."
  (:require [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.server :as server])
  (:import [java.io Closeable]))

(defn -main [& args]
  (when-not (= 1 (count args))
    (throw (IllegalArgumentException. "Usage: clojure -M:subsystem ROOT")))
  (with-open [^Closeable fs (backend/filesystem (first args))]
    (server/serve! fs System/in System/out)))
