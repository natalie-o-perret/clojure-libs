(ns test-runner
  (:require [clojure.java.io :as io]
            [clojure.test :as test]))

(def modules
  ["functionalish" "data" "sql" "api-docs" "protocols/ftp"
   "protocols/irc" "protocols/sftp" "protocols/torrent"])

(defn namespaces [directories]
  (doseq [directory directories]
    (when-not (.isDirectory (io/file directory))
      (throw (ex-info "Missing source directory" {:directory directory}))))
  (for [directory directories
        file (file-seq (io/file directory))
        :when (and (.isFile file) (.endsWith (.getName file) ".clj"))]
    (with-open [reader (java.io.PushbackReader. (io/reader file))]
      (let [form (read reader)]
        (when-not (= 'ns (first form))
          (throw (ex-info "Expected a namespace declaration" {:file (str file)})))
        (second form)))))

(defn -main [& directories]
  (let [names (sort (namespaces (if (seq directories) directories
                                    (cons "test" (map #(str % "/test") modules)))))]
    (when (empty? names)
      (throw (ex-info "No test namespaces found" {})))
    (doseq [name names] (require name))
    (let [result (apply test/run-tests names)]
      (shutdown-agents)
      (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1)))))
