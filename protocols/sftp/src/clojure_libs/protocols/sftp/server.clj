(ns clojure-libs.protocols.sftp.server
  "SFTP v3 subsystem over established streams, without an SSH transport."
  (:require [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io Closeable EOFException IOException InputStream OutputStream]
           [java.nio ByteBuffer]
           [java.nio.channels ByteChannel Channels SeekableByteChannel]
           [java.nio.charset CharacterCodingException]
           [java.nio.file AccessDeniedException InvalidPathException NoSuchFileException]))

(def max-handles 128)
(def ^:private operations (into {} (map (fn [[k v]] [v k]) wire/types)))

(defn- error-status [error]
  (or (:sftp/status (ex-data error))
      (cond
        (instance? NoSuchFileException error) :no-such-file
        (instance? AccessDeniedException error) :permission-denied
        (or (instance? EOFException error) (instance? CharacterCodingException error)
            (instance? InvalidPathException error)) :bad-message
        :else :failure)))

(defn- close-resource! [handle]
  (let [^Closeable resource (or (:channel handle) (:directory handle))]
    (.close resource)))

(defn- get-handle [handles handle kind]
  (let [resource (get @handles handle)]
    (when-not (and resource (or (nil? kind) (contains? resource kind)))
      (throw (IOException. "Invalid handle")))
    resource))

(defn- register! [handles next-handle open-resource]
  (when (>= (count @handles) max-handles) (throw (IOException. "Too many handles")))
  (let [resource (open-resource)
        handle (str "h" (swap! next-handle inc))]
    (swap! handles assoc handle resource)
    {:type :handle :body #(wire/write-string! % handle)}))

(defn- arguments [operation in]
  (let [args (case operation
               :open [(wire/read-string in) (wire/read-u32 in) (wire/read-attrs in)]
               (:close :fstat :opendir :readdir :stat :lstat :remove :rmdir)
               [(wire/read-string in)]
               :read [(wire/read-string in) (wire/read-u64 in) (wire/read-u32 in)]
               :write [(wire/read-string in) (wire/read-u64 in) (wire/read-bytes in)]
               :mkdir [(wire/read-string in) (wire/read-attrs in)]
               :rename [(wire/read-string in) (wire/read-string in)]
               nil)]
    (when args (wire/finish! in))
    args))

(defn- file-offset! [offset length]
  (when (> (+' offset length) Long/MAX_VALUE)
    (throw (IOException. "Offset outside local filesystem range"))))

(defn- dispatch! [fs handles next-handle operation args]
  (let [[a b c] args
        ok {:type :status :status :ok}]
    (case operation
      :open (register! handles next-handle #(backend/open-path fs a b c))
      :opendir (register! handles next-handle #(hash-map :directory (backend/open-directory fs a)))
      :close (let [handle (get-handle handles a nil)]
               (try (close-resource! handle) (finally (swap! handles dissoc a)))
               ok)
      :read
      (let [{:keys [channel read?]} (get-handle handles a :channel)]
        (when-not read? (throw (AccessDeniedException. "Handle is not readable")))
        (when-not (<= 1 c wire/max-data-length) (wire/invalid! "Invalid read length"))
        (file-offset! b c)
        (let [data (byte-array c)
              channel ^SeekableByteChannel channel]
          (.position channel (long b))
          (let [size (.read channel (ByteBuffer/wrap data))]
            (if (neg? size) {:type :status :status :eof}
                {:type :data
                 :body #(wire/write-bytes! % (java.util.Arrays/copyOf data (int size)))}))))
      :write
      (let [{:keys [channel write? append?]} (get-handle handles a :channel)
            channel ^SeekableByteChannel channel]
        (when-not write? (throw (AccessDeniedException. "Handle is not writable")))
        (when (> (alength ^bytes c) wire/max-data-length) (wire/invalid! "Oversized write"))
        ;; Share the backend monitor across sessions, including partial writes.
        (locking fs
          (let [offset (if append? (.size channel) b)]
            (file-offset! offset (alength ^bytes c))
            (.position channel (long offset))
            (let [buffer (ByteBuffer/wrap c)]
              (while (.hasRemaining buffer)
                (when (zero? (.write channel buffer))
                  (throw (IOException. "File write made no progress")))))
            ok)))
      :fstat (let [channel ^SeekableByteChannel (:channel (get-handle handles a :channel))]
               {:type :attrs :body #(wire/write-attrs! % {:size (.size channel)})})
      (:stat :lstat)
      (let [attrs (backend/stat-path fs a (= operation :stat))]
        {:type :attrs :body #(wire/write-attrs! % attrs)})
      :readdir
      (let [directory (:directory (get-handle handles a :directory))
            entries (backend/directory-page! directory)]
        (if (empty? entries) {:type :status :status :eof}
            {:type :name
             :body (fn [out]
                     (wire/write-u32! out (count entries))
                     (doseq [{:keys [name long-name attrs]} entries]
                       (wire/write-string! out name)
                       (wire/write-string! out long-name)
                       (wire/write-attrs! out attrs)))}))
      :mkdir (do (backend/mkdir-path! fs a b) ok)
      :remove (do (backend/remove-path! fs a false) ok)
      :rmdir (do (backend/remove-path! fs a true) ok)
      :rename (do (backend/rename-path! fs a b) ok)
      {:type :status :status :unsupported})))

(defn- response! [out id response]
  (wire/write-packet!
   out (get wire/types (:type response))
   (wire/encode
    (fn [payload]
      (if (= :status (:type response))
        (wire/write-status! payload id (:status response) (name (:status response)))
        (do (wire/write-u32! payload id) ((:body response) payload)))))))

(defn serve!
  "Block until EOF. Own and close streams and all handles, but not the backend."
  ([fs ^ByteChannel channel]
   (serve! fs (Channels/newInputStream channel) (Channels/newOutputStream channel)))
  ([fs ^InputStream in ^OutputStream out]
   (let [handles (atom {}) next-handle (atom 0)]
     (try
       (when-let [init (wire/read-packet in)]
         (when-not (= (:init wire/types) (:type init)) (wire/invalid! "Expected INIT"))
         (let [payload (wire/reader (:payload init))]
           (when (< (wire/read-u32 payload) 3) (wire/invalid! "SFTP v3 required"))
           (wire/finish! payload))
         (wire/write-packet! out (:version wire/types) (wire/encode #(wire/write-u32! % 3)))
         (loop []
           (when-let [packet (wire/read-packet in)]
             (let [payload (wire/reader (:payload packet))
                   id (wire/read-u32 payload)
                   operation (get operations (:type packet))
                   response (try
                              (dispatch! fs handles next-handle operation (arguments operation payload))
                              (catch Exception error {:type :status :status (error-status error)}))]
               (response! out id response))
             (recur))))
       (finally
         (doseq [resource (vals @handles)]
           (try (close-resource! resource) (catch Exception _)))
         (try (.close out) (finally (.close in))))))))
