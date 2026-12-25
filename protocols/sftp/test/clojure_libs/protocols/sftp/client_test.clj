(ns clojure-libs.protocols.sftp.client-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.server :as server]
            [clojure-libs.protocols.sftp.test-support :as support]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable IOException
            FilterInputStream FilterOutputStream InputStream OutputStream]
           [java.nio ByteBuffer]
           [java.nio.channels ByteChannel]))

(defn- byte-channel ^ByteChannel [{:keys [in out]}]
  (let [open? (atom true)]
    (reify ByteChannel
      (isOpen [_] @open?)
      (close [_]
        (when (compare-and-set! open? true false)
          (try (.close ^OutputStream out) (finally (.close ^InputStream in)))))
      (read [_ buffer]
        (if (zero? (.remaining ^ByteBuffer buffer)) 0
            (let [data (byte-array (min 32768 (.remaining ^ByteBuffer buffer)))
                  size (.read ^InputStream in data)]
              (when (pos? size) (.put ^ByteBuffer buffer data 0 size))
              size)))
      (write [_ buffer]
        (let [size (.remaining ^ByteBuffer buffer) data (byte-array size)]
          (.get ^ByteBuffer buffer data)
          (.write ^OutputStream out data)
          size)))))

(deftest supplied-byte-channels-and-java-streams
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (let [[left right] (map byte-channel (support/pipe-pair))
            result (promise)
            thread (doto (Thread. #(deliver result (try (server/serve! fs left)
                                                        (catch Throwable error error))))
                     (.setDaemon true) (.start))]
        (with-open [connection (client/connect right)]
          (with-open [out (client/output-stream (client/create connection "/stream"))]
            (.write out 255)
            (.write out (byte-array [0 -128]))
            (.write out (byte-array [3 4 5]) 1 1))
          (with-open [in (client/input-stream (client/open connection "/stream"))]
            (is (= 0 (.read in (byte-array 0))))
            (is (= 255 (.read in)))
            (let [data (byte-array 2)]
              (is (= 2 (.read in data)))
              (is (= [0 -128] (vec data))))
            (is (= 4 (.read in)))
            (is (= -1 (.read in)))))
        (.join thread 5000)
        (is (nil? (deref result 0 ::timeout)) (str (deref result 0 ::timeout)))
        (is (not (.isOpen left)))
        (is (not (.isOpen right)))))))

(deftest closing-client-unblocks-an-in-flight-request
  (let [[left right] (support/pipe-pair)
        blocked (promise) release (promise) done (promise)
        peer (doto
              (Thread.
               #(with-open [in ^InputStream (:in left) out ^OutputStream (:out left)]
                  (wire/read-packet in)
                  (wire/write-packet! out 2 (wire/encode (fn [out] (wire/write-u32! out 3))))
                  (wire/read-packet in)
                  (deliver blocked true)
                  @release))
               (.setDaemon true) (.start))
        connection (client/connect (:in right) (:out right))
        caller (doto (Thread. #(deliver done (try (client/stat connection "/waiting")
                                                  (catch Throwable error error))))
                 (.setDaemon true) (.start))]
    (try
      (is (= true (deref blocked 5000 ::timeout)))
      (.close ^Closeable connection)
      (.close ^Closeable connection)
      (is (instance? IOException (deref done 5000 ::timeout)))
      (is (thrown? IOException (client/stat connection "/closed")))
      (finally (deliver release true) (.join peer 5000) (.join caller 5000)))))

(deftest invalid-peer-responses-close-the-session
  (doseq [packet [[:attrs #(do (wire/write-u32! % 99) (wire/write-attrs! % {}))]
                  [:status #(do (wire/write-u32! % 1) (wire/write-u32! % 2)
                                (wire/write-string! % "missing-language"))]
                  [:data #(do (wire/write-u32! % 1) (wire/write-bytes! % (byte-array [1])))]]]
    (let [[left right] (support/pipe-pair)
          release (promise)
          peer (doto
                (Thread.
                 #(with-open [in ^InputStream (:in left) out ^OutputStream (:out left)]
                    (wire/read-packet in)
                    (wire/write-packet! out 2 (wire/encode (fn [out] (wire/write-u32! out 3))))
                    (wire/read-packet in)
                    (.write out (support/packet-bytes (first packet) (second packet)))
                    @release))
                 (.setDaemon true) (.start))]
      (try
        (with-open [connection (client/connect (:in right) (:out right))]
          (is (thrown? Exception (client/stat connection "/")))
          (is @(:closed connection)))
        (finally (deliver release true) (.join peer 5000)))))
  (is (thrown? clojure.lang.ExceptionInfo
               (client/connect (ByteArrayInputStream. (support/packet-bytes :version #(wire/write-u32! % 4)))
                               (ByteArrayOutputStream.)))))

(deftest empty-name-closes-without-a-cleanup-request
  (doseq [close-fails? [false true]]
    (let [[left right] (support/pipe-pair)
          release (promise) followup (promise) result (promise)
          input-closed (atom false) output-closed (atom false)
          peer (doto
                (Thread.
                 #(with-open [in ^InputStream (:in left) out ^OutputStream (:out left)]
                    (wire/read-packet in)
                    (.write out (support/packet-bytes :version (fn [out] (wire/write-u32! out 3))))
                    (.flush out)
                    (let [id (wire/read-u32 (wire/reader (:payload (wire/read-packet in))))]
                      (.write out (support/packet-bytes :handle
                                                        (fn [out]
                                                          (wire/write-u32! out id)
                                                          (wire/write-string! out "directory")))))
                    (.flush out)
                    (let [id (wire/read-u32 (wire/reader (:payload (wire/read-packet in))))]
                      (.write out (support/packet-bytes :name
                                                        (fn [out]
                                                          (wire/write-u32! out id)
                                                          (wire/write-u32! out 0)))))
                    (.flush out)
                    (deliver followup (wire/read-packet in))
                    @release))
                 (.setDaemon true) (.start))
          connection (client/connect
                      (proxy [FilterInputStream] [(:in right)]
                        (close [] (reset! input-closed true) (proxy-super close)))
                      (proxy [FilterOutputStream] [(:out right)]
                        (close []
                          (reset! output-closed true)
                          (proxy-super close)
                          (when close-fails? (throw (IOException. "Transport close failed"))))))
          caller (doto (Thread. #(deliver result (try (client/read-dir connection "/")
                                                      (catch Throwable error error))))
                   (.setDaemon true) (.start))]
      (try
        (let [error (deref result 2000 ::timeout)]
          (is (instance? clojure.lang.ExceptionInfo error) "Protocol errors must return promptly")
          (when (instance? Throwable error)
            (is (= "Empty directory page without EOF" (.getMessage ^Throwable error)))
            (is (= :bad-message (:sftp/status (ex-data error)))))
          (is @(:closed connection))
          (is @input-closed)
          (is @output-closed)
          (is (nil? (deref followup 2000 ::timeout)) "The peer must see EOF, not a CLOSE request")
          (is (nil? @(:pending connection))))
        (finally
          (try (.close ^Closeable connection) (catch IOException _))
          (deliver release true)
          (.join peer 5000)
          (.join caller 5000))))))
