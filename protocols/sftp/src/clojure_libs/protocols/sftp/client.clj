(ns clojure-libs.protocols.sftp.client
  "Synchronous, thread-safe SFTP over caller-supplied streams or a ByteChannel."
  (:refer-clojure :exclude [read read-string])
  (:require [clojure.java.io :as io]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io Closeable EOFException InputStream OutputStream]
           [java.nio.channels ByteChannel Channels]))

(defrecord Client [in out lock next-id closed extensions pending reader-thread]
  Closeable
  (close [_]
    (when (compare-and-set! closed false true)
      (when-let [reply (first (swap-vals! pending (constantly nil)))]
        (deliver reply (java.io.IOException. "SFTP client is closed")))
      (when-let [^Thread thread @reader-thread]
        (when-not (identical? thread (Thread/currentThread)) (.interrupt thread)))
      (try (.close ^OutputStream out)
           (finally (.close ^InputStream in))))))

(defn- start-reader! [client]
  (let [thread (Thread.
                (fn []
                  (try
                    (loop []
                      (when-not @(:closed client)
                        (let [packet (or (wire/read-packet (:in client)) (throw (EOFException.)))
                              reply (first (swap-vals! (:pending client) (constantly nil)))]
                          (when-not reply (wire/invalid! "Unsolicited SFTP reply"))
                          (deliver reply packet))
                        (recur)))
                    (catch Exception error
                      (when-let [reply (first (swap-vals! (:pending client) (constantly nil)))]
                        (deliver reply error))
                      (try (.close ^Closeable client) (catch Exception _))))))]
    (.setDaemon thread true)
    (reset! (:reader-thread client) thread)
    (.start thread)))

(defn connect
  "Negotiate v3 on an established subsystem. Closing the client owns both streams."
  ([^ByteChannel channel]
   (connect (Channels/newInputStream channel) (Channels/newOutputStream channel)))
  ([^InputStream in ^OutputStream out]
   (let [client (->Client in out (Object.) (wire/request-id-source) (atom false) (atom [])
                          (atom nil) (atom nil))]
     (try
       (wire/write-packet! out (:init wire/types) (wire/encode #(wire/write-u32! % 3)))
       (let [packet (or (wire/read-packet in) (throw (EOFException. "SFTP version negotiation ended")))
             payload (wire/reader (:payload packet))]
         (when-not (and (= (:version wire/types) (:type packet))
                        (= 3 (wire/read-u32 payload)))
           (wire/invalid! "Expected SFTP VERSION 3"))
         (reset! (:extensions client)
                 (loop [result []]
                   (if (zero? (.available payload)) result
                       (recur (conj result [(wire/read-string payload)
                                            (wire/read-bytes payload)]))))))
       (start-reader! client)
       client
       (catch Throwable error
         (try (.close ^Closeable client) (catch Throwable _))
         (throw error))))))

(defn- exchange! [client operation write-body expected read-body eof?]
  (locking (:lock client)
    (when @(:closed client) (throw (java.io.IOException. "SFTP client is closed")))
    (let [id ((:next-id client))
          reply (promise)
          payload (wire/encode #(do (wire/write-u32! % id) (write-body %)))]
      (reset! (:pending client) reply)
      (try
        (when @(:closed client) (throw (java.io.IOException. "SFTP client is closed")))
        (wire/write-packet! (:out client) (get wire/types operation) payload)
        (let [packet @reply
              _ (when (instance? Throwable packet) (throw packet))
              input (wire/reader (:payload packet))]
          (when-not (= id (wire/read-u32 input)) (wire/invalid! "Reply request ID mismatch"))
          (if (= (:status wire/types) (:type packet))
            (let [status (wire/read-status input)]
              (wire/finish! input)
              (cond
                (and (= expected :status) (zero? (:code status))) nil
                (and eof? (= 1 (:code status))) nil
                :else (throw (ex-info (str "SFTP: " (:message status))
                                      (assoc status :sftp/code (:code status))))))
            (do
              (when-not (= (get wire/types expected) (:type packet))
                (wire/invalid! "Unexpected reply type"))
              (let [result (read-body input)]
                (wire/finish! input)
                result))))
        (catch Throwable error
          (when-not (:sftp/code (ex-data error))
            (try (.close ^Closeable client) (catch Throwable _)))
          (throw error))
        (finally (compare-and-set! (:pending client) reply nil))))))

(defn- status! [client operation write-body]
  (exchange! client operation write-body :status identity false))

(defn close-handle! [client handle]
  (status! client :close #(wire/write-bytes! % handle)))

(defrecord RemoteFile [client handle offset closed]
  Closeable
  (close [_]
    (when (compare-and-set! closed false true)
      (when-not @(:closed client) (close-handle! client handle)))))

(defn open-file
  "Open a file with v3 integer flags and an optional attributes map."
  ([client path flags] (open-file client path flags {}))
  ([client path flags attrs]
   (let [handle (exchange! client :open
                           #(do (wire/write-string! % path)
                                (wire/write-u32! % flags)
                                (wire/write-attrs! % attrs))
                           :handle wire/read-bytes false)]
     (->RemoteFile client handle (atom 0) (atom false)))))

(defn open [client path] (open-file client path 1))
(defn create [client path] (open-file client path 26))
(defn append [client path] (open-file client path 6))

(defn- ensure-open! [file]
  (when @(:closed file) (throw (java.io.IOException. "SFTP file is closed"))))

(defn read-at!
  "Return at most length binary bytes, or nil at EOF."
  [file offset length]
  (ensure-open! file)
  (when-not (<= 1 length wire/max-data-length)
    (throw (IllegalArgumentException. "Read length must be 1..32768")))
  (exchange! (:client file) :read
             #(do (wire/write-bytes! % (:handle file))
                  (wire/write-u64! % offset) (wire/write-u32! % length))
             :data (fn [in]
                     (let [data (wire/read-bytes in)]
                       (when-not (<= 1 (alength data) length)
                         (wire/invalid! "Invalid DATA length"))
                       data)) true))

(defn write-at!
  "Write one binary chunk at offset. Return its byte count."
  [file offset ^bytes data]
  (ensure-open! file)
  (when (> (alength data) wire/max-data-length)
    (throw (IllegalArgumentException. "Write chunk exceeds 32768 bytes")))
  (status! (:client file) :write
           #(do (wire/write-bytes! % (:handle file))
                (wire/write-u64! % offset) (wire/write-bytes! % data)))
  (alength data))

(defn read! [file length]
  (locking (:offset file)
    (let [data (read-at! file @(:offset file) length)]
      (when data (swap! (:offset file) + (alength ^bytes data)))
      data)))

(defn write! [file ^bytes data]
  (locking (:offset file)
    (let [written (write-at! file @(:offset file) data)]
      (swap! (:offset file) + written)
      written)))

(defn seek! [file offset]
  (ensure-open! file)
  (when-not (and (integer? offset) (<= 0 offset Long/MAX_VALUE))
    (throw (IllegalArgumentException. "Offset outside local file range")))
  (locking (:offset file) (reset! (:offset file) offset)))

(defn input-stream ^InputStream [file]
  (proxy [InputStream] []
    (read
      ([] (if-let [data (read! file 1)] (bit-and 255 (aget ^bytes data 0)) -1))
      ([data] (.read ^InputStream this data 0 (alength ^bytes data)))
      ([data offset length]
       (java.util.Objects/checkFromIndexSize (int offset) (int length) (alength ^bytes data))
       (if (zero? length) 0
           (if-let [chunk (read! file (min length wire/max-data-length))]
             (let [size (alength ^bytes chunk)]
               (System/arraycopy chunk 0 data offset size)
               size)
             -1))))
    (close [] (.close ^Closeable file))))

(defn output-stream ^OutputStream [file]
  (proxy [OutputStream] []
    (write
      ([value]
       (if (bytes? value)
         (.write ^OutputStream this ^bytes value 0 (alength ^bytes value))
         (write! file (byte-array [(unchecked-byte value)]))))
      ([data offset length]
       (java.util.Objects/checkFromIndexSize (int offset) (int length) (alength ^bytes data))
       (loop [offset offset remaining length]
         (when (pos? remaining)
           (let [size (min remaining wire/max-data-length)]
             (write! file (java.util.Arrays/copyOfRange ^bytes data (int offset) (int (+ offset size))))
             (recur (+ offset size) (- remaining size)))))))
    (close [] (.close ^Closeable file))))

(defn upload! [client path source]
  (with-open [out (output-stream (create client path))]
    (io/copy source out)))

(defn download! [client path destination]
  (with-open [in (input-stream (open client path))]
    (io/copy in destination)))

(defn stat [client path]
  (exchange! client :stat #(wire/write-string! % path) :attrs wire/read-attrs false))

(defn lstat [client path]
  (exchange! client :lstat #(wire/write-string! % path) :attrs wire/read-attrs false))

(defn fstat [file]
  (ensure-open! file)
  (exchange! (:client file) :fstat #(wire/write-bytes! % (:handle file)) :attrs wire/read-attrs false))

(defn mkdir!
  ([client path] (mkdir! client path {}))
  ([client path attrs]
   (status! client :mkdir #(do (wire/write-string! % path) (wire/write-attrs! % attrs)))))

(defn remove! [client path] (status! client :remove #(wire/write-string! % path)))
(defn rmdir! [client path] (status! client :rmdir #(wire/write-string! % path)))
(defn rename! [client from to]
  (status! client :rename #(do (wire/write-string! % from) (wire/write-string! % to))))

(defn read-dir [client path]
  (let [handle (exchange! client :opendir #(wire/write-string! % path) :handle wire/read-bytes false)]
    (try
      (loop [entries []]
        (if-let [page (exchange! client :readdir #(wire/write-bytes! % handle) :name
                                 (fn [^java.io.DataInputStream in]
                                   (let [count (wire/read-u32 in)]
                                     (when (zero? count)
                                       (wire/invalid! "Empty directory page without EOF"))
                                     (when (> count (quot (.available in) 12))
                                       (wire/invalid! "Invalid NAME count"))
                                     (vec (repeatedly count
                                                      #(hash-map :name (wire/read-string in)
                                                                 :long-name (wire/read-string in)
                                                                 :attrs (wire/read-attrs in)))))) true)]
          (recur (into entries (remove #(#{"." ".."} (:name %)) page)))
          entries))
      (finally (when-not @(:closed client) (close-handle! client handle))))))
