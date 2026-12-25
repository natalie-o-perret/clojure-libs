(ns clojure-libs.protocols.irc.support
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message])
  (:import [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]))

(defn eventually
  ([pred] (eventually pred 4000))
  ([pred timeout-ms]
   (let [deadline (+ (System/nanoTime) (* timeout-ms 1000000))]
     (loop []
       (cond (pred) true
             (< (System/nanoTime) deadline) (do (Thread/sleep 5) (recur))
             :else false)))))

(defn take-message!
  ([client predicate] (take-message! client predicate 4000))
  ([client predicate timeout-ms]
   (let [deadline (+ (System/nanoTime) (* timeout-ms 1000000))]
     (loop [seen []]
       (let [remaining (quot (- deadline (System/nanoTime)) 1000000)]
         (when-not (pos? remaining) (throw (ex-info "Expected IRC message was not received" {:seen seen})))
         (if-let [msg (client/receive! client (min 100 remaining))]
           (if (predicate msg) msg (recur (vec (take-last 10 (conj seen msg)))))
           (recur seen)))))))

(defn command? [command] #(= command (:command %)))
(defn text? [text] #(and (= "PRIVMSG" (:command %)) (= text (message/trailing %))))

(defn messages-through! [client predicate]
  (let [messages (atom [])]
    (take-message! client #(do (swap! messages conj %) (predicate %)))
    @messages))

(defn joined! [client channel]
  (client/send-command! client "JOIN" channel)
  (take-message! client #(and (= "366" (:command %)) (= channel (message/param % 1)))))

(defn temp-dir []
  (let [file (io/file (.toURI (io/resource "clojure_libs/protocols/irc/support.clj")))
        module (nth (iterate #(.getParentFile ^java.io.File %) file) 5)]
    (Files/createTempDirectory (.toPath module) ".test-" (make-array FileAttribute 0))))

(defn delete-temp! [^Path dir]
  (with-open [paths (Files/walk dir (make-array java.nio.file.FileVisitOption 0))]
    (doseq [path (reverse (sort-by #(.getNameCount ^Path %) (iterator-seq (.iterator paths))))]
      (Files/deleteIfExists path))))

(defn key-store! [^Path dir]
  (let [path (str (.resolve dir "tls.p12"))
        command [(str (System/getProperty "java.home") "/bin/keytool") "-genkeypair" "-alias" "irc"
                 "-keyalg" "RSA" "-keysize" "2048" "-validity" "1" "-dname" "CN=localhost"
                 "-ext" "SAN=dns:localhost" "-storetype" "PKCS12" "-storepass" "changeit"
                 "-keystore" path "-noprompt"]
        process (.start (doto (ProcessBuilder. ^java.util.List command) (.redirectErrorStream true)))
        output (slurp (.getInputStream process))]
    (when-not (zero? (.waitFor process)) (throw (ex-info "keytool failed" {:output output})))
    path))
