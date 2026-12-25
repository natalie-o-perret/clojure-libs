(ns clojure-libs.protocols.sftp.append-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.server :as server]
            [clojure-libs.protocols.sftp.test-support :as support])
  (:import [java.io Closeable]
           [java.nio ByteBuffer]
           [java.nio.channels SeekableByteChannel]
           [java.nio.file Files OpenOption]
           [java.util.concurrent CountDownLatch TimeUnit]))

(defn- partial-channel [^SeekableByteChannel channel ^CountDownLatch snapshots]
  (let [first-size? (atom true)]
    (reify SeekableByteChannel
      (isOpen [_] (.isOpen channel))
      (close [_] (.close channel))
      (position [_] (.position channel))
      (position [this offset] (.position channel offset) this)
      (truncate [this size] (.truncate channel size) this)
      (size [_]
        (let [size (.size channel)]
          ;; Align stale EOF snapshots without deadlocking a correctly locked writer.
          (when (compare-and-set! first-size? true false)
            (.countDown snapshots)
            (.await snapshots 200 TimeUnit/MILLISECONDS))
          size))
      (read [_ buffer] (.read channel buffer))
      (write [_ buffer]
        (let [buffer ^ByteBuffer buffer limit (.limit buffer)]
          (try
            (.limit buffer (min limit (inc (.position buffer))))
            (let [written (.write channel buffer)] (Thread/yield) written)
            (finally (.limit buffer limit))))))))

(defn- partial-backend [fs snapshots]
  (reify backend/Backend
    (stat-path [_ path follow?] (backend/stat-path fs path follow?))
    (open-path [_ path flags attrs]
      (update (backend/open-path fs path flags attrs) :channel partial-channel snapshots))
    (open-directory [_ path] (backend/open-directory fs path))
    (mkdir-path! [_ path attrs] (backend/mkdir-path! fs path attrs))
    (remove-path! [_ path directory?] (backend/remove-path! fs path directory?))
    (rename-path! [_ from to] (backend/rename-path! fs from to))))

(defn- session [fs]
  (let [[left right] (support/pipe-pair)
        result (promise)
        thread (doto (Thread. #(deliver result (try (server/serve! fs (:in left) (:out left))
                                                    (catch Throwable error error))))
                 (.setDaemon true) (.start))]
    {:client (client/connect (:in right) (:out right)) :result result :thread thread}))

(defn- record-bytes [writer n]
  (mapv unchecked-byte [writer (bit-shift-right n 8) (bit-and n 255) 255]))

(deftest concurrent-appends-preserve-every-record-and-offset
  (support/with-directory [root]
    (let [path (.resolve root "log") prefix [0 -128 127 -1]]
      (Files/write path (byte-array prefix) (make-array OpenOption 0))
      (with-open [fs (backend/filesystem root)]
        (let [shared (partial-backend fs (CountDownLatch. 4))
              peers (vec (repeatedly 4 #(session shared)))
              files (mapv #(client/append (:client %) "/log") peers)
              start (promise) release (promise)
              jobs (mapv
                    (fn [writer file]
                      (let [result (promise)
                            thread (doto
                                    (Thread.
                                     #(do (deliver result
                                                   (try
                                                     @start
                                                     (client/seek! file (+ 1000000 writer))
                                                     (reduce + (for [n (range 500)]
                                                                 (client/write! file (byte-array (record-bytes writer n)))))
                                                     (catch Throwable error error)))
                                          @release))
                                     (.setDaemon true) (.start))]
                        {:result result :thread thread}))
                    (range 4) files)]
          (try
            (deliver start true)
            (is (= [2000 2000 2000 2000] (mapv #(deref (:result %) 15000 ::timeout) jobs)))
            (let [data (vec (Files/readAllBytes path))]
              (is (= prefix (subvec data 0 4)))
              (is (= 8004 (count data)))
              (is (true? (= (frequencies (for [writer (range 4) n (range 500)] (record-bytes writer n)))
                            (frequencies (map vec (partition 4 (drop 4 data))))))
                  "Every acknowledged record must be complete and occur exactly once"))
            (is (= [1002000 1002001 1002002 1002003] (mapv #(deref (:offset %)) files)))
            ;; A positioned write must still honour its offset rather than append.
            (with-open [file (client/open-file (:client (first peers)) "/log" 2)]
              (client/seek! file 1)
              (is (= 1 (client/write! file (byte-array [42]))))
              (is (= 2 @(:offset file))))
            (is (= [0 42 127 -1] (vec (take 4 (Files/readAllBytes path)))))
            (is (= 8004 (Files/size path)))
            (finally
              (doseq [file files] (.close ^Closeable file))
              (doseq [{:keys [client result thread]} peers]
                (.close ^Closeable client)
                (is (nil? (deref result 5000 ::timeout)))
                (.join ^Thread thread 5000))
              (deliver release true)
              (doseq [{:keys [thread]} jobs] (.join ^Thread thread 5000)))))))))
