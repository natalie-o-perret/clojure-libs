(ns clojure-libs.protocols.torrent.cli
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.output :as output]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage "usage: torrent info <file.torrent> | download [-o path] <file.torrent>")

(defn- read-torrent [file]
  (with-open [input (io/input-stream file)] (metainfo/decode input)))

(defn run
  "Run a CLI command, throwing on errors so callers can choose an exit policy."
  [args]
  (let [[command & args] args]
    (case command
      "info"
      (do (when-not (= 1 (count args)) (b/fail usage))
          (let [meta (read-torrent (first args)) info (:info meta)]
            (println "Name:        " (:name info))
            (println "InfoHash:    " (metainfo/hash-string (:info-hash meta)))
            (println "PieceLength: " (:piece-length info))
            (println "Pieces:      " (count (:pieces info)))
            (println "TotalLength: " (metainfo/total-length info))
            (when (:announce meta) (println "Announce:    " (:announce meta)))
            (when (:comment meta) (println "Comment:     " (:comment meta)))
            (when (:created-by meta) (println "CreatedBy:   " (:created-by meta)))
            (when (:files info)
              (println "Files:")
              (doseq [{:keys [path length]} (:files info)]
                (println " " (str/join "/" path) (str "(" length " bytes)"))))
            (when (seq (metainfo/trackers meta))
              (println "Trackers:")
              (doseq [url (metainfo/trackers meta)] (println " " url)))))
      "download"
      (let [[destination file] (cond
                                 (and (= 1 (count args)) (not (str/starts-with? (first args) "-")))
                                 [nil (first args)]
                                 (and (= 3 (count args)) (= "-o" (first args)))
                                 [(second args) (nth args 2)]
                                 :else (b/fail usage))
            meta (read-torrent file)
            result (output/download! meta (or destination (:name (:info meta))))]
        (println "Downloaded" (:name (:info meta)) "to" (:destination result)))
      (b/fail usage))))

(defn -main [& args]
  (try (run args)
       (catch Exception e
         (binding [*out* *err*] (println (.getMessage e)))
         (System/exit 1))))
