(ns benchmarks
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-libs.data.json :as json]
            [clojure-libs.data.yaml :as yaml]
            [clojure-libs.functionalish.taskseq :as taskseq]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.torrent.bencode :as bencode])
  (:import [java.io File StringReader]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays]
           [javax.tools JavaCompiler ToolProvider]))

(def cases
  (let [records (mapv #(hash-map "id" % "name" (str "item-" %) "active" (even? %)) (range 64))
        document (json/marshal records)
        stream (str/join "\n" (map json/marshal records))
        yaml-input "# settings\nname: 'sample'\nenabled: true\nports: [8080, 8081]\nmessage: |\n  hello\n  world\n"
        irc-line "@time=2026-12-25T00:00:00Z;account=alice;+typing=active :alice!user@localhost PRIVMSG #room :hello world"
        wire (bencode/encode {"name" "sample.bin" "length" 65536 "pieces" (byte-array (map unchecked-byte (range 256)))})
        pipeline (-> (taskseq/from-seq (vec (range 1024)))
                     (taskseq/filter-async (fn [_ n] (even? n)))
                     (taskseq/map-async (fn [_ n] (inc n)))
                     (taskseq/take 128))]
    {"json-decode" {:run #(json/unmarshal document) :valid? #(= records %)}
     "json-stream" {:run #(with-open [reader (StringReader. stream)]
                            (let [decode (json/new-decoder reader)]
                              (loop [values []]
                                (let [value (decode)]
                                  (if (= json/eof value) values (recur (conj values value)))))))
                    :valid? #(= records %)}
     "yaml-format" {:run #(yaml/format yaml-input)
                    :valid? #(and (str/includes? % "# settings")
                                  (= (yaml/unmarshal yaml-input) (yaml/unmarshal %)))}
     "irc-parse" {:run #(message/parse irc-line)
                  :valid? #(and (= ["#room" "hello world"] (:params %)) (= "alice" (get-in % [:tags "account"])))}
     "bencode-decode" {:run #(bencode/decode wire) :valid? #(Arrays/equals wire (bencode/encode %))}
     "task-pipeline" {:run #(taskseq/to-vector pipeline)
                      :valid? #(= {:values (vec (range 1 256 2)) :error nil} %)}}))

(defn operation [name]
  (let [{:keys [run valid?]} (get cases name)]
    (when-not run (throw (ex-info "Unknown benchmark" {:case name})))
    (when-not (valid? (run)) (throw (ex-info "Benchmark fixture failed validation" {:case name})))
    run))

(defn -main [& args]
  (let [^JavaCompiler compiler (ToolProvider/getSystemJavaCompiler)
        _ (when-not compiler (throw (ex-info "Benchmarks require a JDK with javac" {})))
        target (Files/createDirectories (.toPath (io/file "target")) (make-array FileAttribute 0))
        classes (str (Files/createTempDirectory target "jmh-" (make-array FileAttribute 0)))
        classpath (System/getProperty "java.class.path")
        source (str (io/file (.toURI (io/resource "java/LibraryBenchmark.java"))))
        exit (.run compiler nil System/out System/err
                   (into-array String ["-cp" classpath "-processor" "org.openjdk.jmh.generators.BenchmarkProcessor"
                                       "-d" classes "-s" classes source]))]
    (when-not (zero? exit) (throw (ex-info "Benchmark compilation failed" {:exit exit})))
    (let [command (concat [(str (io/file (System/getProperty "java.home") "bin" "java"))
                           "-cp" (str classes File/pathSeparator classpath)
                           "org.openjdk.jmh.Main" "clojure_libs.benchmark.LibraryBenchmark"
                           "-prof" "gc" "-rf" "json" "-foe" "true"]
                          (when-not (some #{"-rff"} args) ["-rff" "target/bench.json"]) args)
          process (.start (doto (ProcessBuilder. ^java.util.List (vec command)) (.inheritIO)))]
      (try
        (let [exit (.waitFor process)]
          (when-not (zero? exit) (throw (ex-info "JMH failed" {:exit exit}))))
        (finally (.destroy process))))))
