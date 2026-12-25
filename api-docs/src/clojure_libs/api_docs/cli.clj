(ns clojure-libs.api-docs.cli
  "Generate static OpenAPI JSON from an EDN definition, without evaluating source."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure-libs.api-docs.openapi :as openapi])
  (:import [java.io PushbackReader]
           [java.nio.file AtomicMoveNotSupportedException CopyOption Files StandardCopyOption]))

(defn write-spec!
  "Atomically replace output with generated JSON. Return the output path."
  [definition output]
  (let [text (str (json/write-str (openapi/document definition)) "\n")
        destination (.toPath (.getAbsoluteFile (io/file output)))
        temporary (Files/createTempFile (.getParent destination) ".openapi-" ".json"
                                        (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (spit (.toFile temporary) text :encoding "UTF-8")
      (try
        (Files/move temporary destination
                    (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
        (catch AtomicMoveNotSupportedException _
          (Files/move temporary destination (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))
      output
      (finally (Files/deleteIfExists temporary)))))

(defn -main [& args]
  (when-not (<= 1 (count args) 2)
    (throw (IllegalArgumentException. "Usage: clojure -M -m clojure-libs.api-docs.cli definition.edn [openapi.json|-]")))
  (let [[input output] args
        definition (with-open [reader (PushbackReader. (io/reader input :encoding "UTF-8"))]
                     (let [eof (Object.)
                           definition (edn/read {:eof eof} reader)]
                       (when-not (identical? eof (edn/read {:eof eof} reader))
                         (throw (IllegalArgumentException. "Expected one EDN definition")))
                       definition))]
    (if (or (nil? output) (= "-" output))
      (println (openapi/openapi definition))
      (write-spec! definition output))))
