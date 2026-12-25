(ns clojure-libs.protocols.sftp.backend
  "Filesystem operations used by the subsystem server."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io Closeable IOException]
           [java.nio.file AccessDeniedException Files LinkOption NoSuchFileException
            Path Paths SecureDirectoryStream StandardOpenOption FileAlreadyExistsException]
           [java.nio.file.attribute FileAttribute PosixFileAttributeView
            PosixFileAttributes PosixFilePermission PosixFilePermissions]))

(defprotocol Backend
  (stat-path [fs path follow?])
  (open-path [fs path flags attrs])
  (open-directory [fs path])
  (mkdir-path! [fs path attrs])
  (remove-path! [fs path directory?])
  (rename-path! [fs from to]))

(defprotocol DirectoryHandle
  (directory-page! [directory] "Return a bounded page, or an empty collection at EOF."))

(def ^:private nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private stage-prefix ".sftp-stage-")
(def ^:private permission-bits
  {PosixFilePermission/OWNER_READ 256 PosixFilePermission/OWNER_WRITE 128
   PosixFilePermission/OWNER_EXECUTE 64 PosixFilePermission/GROUP_READ 32
   PosixFilePermission/GROUP_WRITE 16 PosixFilePermission/GROUP_EXECUTE 8
   PosixFilePermission/OTHERS_READ 4 PosixFilePermission/OTHERS_WRITE 2
   PosixFilePermission/OTHERS_EXECUTE 1})

(defn- denied! [message] (throw (AccessDeniedException. message)))
(defn- name-path ^Path [^String name] (Paths/get name (make-array String 0)))

(defn- components [^String path]
  (when (or (> (count path) 4096) (str/includes? path "\u0000")
            (str/includes? path "\\"))
    (denied! "Invalid virtual path"))
  (let [parts (vec (clojure.core/remove #{"" "."} (str/split path #"/")))]
    (when (or (> (count parts) 256)
              (some #(or (= ".." %) (str/starts-with? % stage-prefix)) parts))
      (denied! "Path leaves the served filesystem"))
    parts))

(defn- attributes ^PosixFileAttributes [^SecureDirectoryStream directory ^Path name]
  (.readAttributes ^PosixFileAttributeView
   (.getFileAttributeView directory name PosixFileAttributeView nofollow)))

(defn- child-directory ^SecureDirectoryStream [^SecureDirectoryStream directory ^Path name]
  (when (.isSymbolicLink (attributes directory name))
    (denied! "Symlink traversal is disabled"))
  (.newDirectoryStream directory name nofollow))

(defn- with-parent [^SecureDirectoryStream root parts f]
  (if (> (count parts) 1)
    (with-open [directory (child-directory root (name-path (first parts)))]
      (with-parent directory (subvec parts 1) f))
    (f root (name-path (or (first parts) ".")))))

(defn- non-root [parts]
  (when (empty? parts) (denied! "The filesystem root cannot be modified"))
  parts)

(defn- unix-time [time]
  (let [seconds (.getEpochSecond (.toInstant ^java.nio.file.attribute.FileTime time))]
    (when-not (<= 0 seconds 4294967295)
      (throw (IOException. "Timestamp outside SFTP v3 range")))
    seconds))

(defn- attr-map [^PosixFileAttributes attrs]
  {:size (.size attrs)
   :permissions (bit-or (cond (.isDirectory attrs) 16384
                              (.isSymbolicLink attrs) 40960
                              :else 32768)
                        (reduce bit-or 0 (map permission-bits (.permissions attrs))))
   :atime (unix-time (.lastAccessTime attrs))
   :mtime (unix-time (.lastModifiedTime attrs))})

(defn- creation-attrs [attrs default-mode]
  (when (seq (dissoc attrs :permissions))
    (throw (ex-info "Only creation permissions are supported" {:sftp/status :unsupported})))
  (let [mode (get attrs :permissions default-mode)]
    (into-array FileAttribute
                [(PosixFilePermissions/asFileAttribute
                  (set (for [[permission bit] permission-bits
                             :when (not (zero? (bit-and mode bit)))] permission)))])))

(defn- absent! [directory name]
  (try
    (attributes directory name)
    (throw (FileAlreadyExistsException. (str name)))
    (catch NoSuchFileException _)))

(defrecord Directory [stream iterator closed]
  Closeable
  (close [_]
    (when (compare-and-set! closed false true) (.close ^SecureDirectoryStream stream)))
  DirectoryHandle
  (directory-page! [_]
    (when @closed (throw (IOException. "Directory is closed")))
    (let [iterator ^java.util.Iterator iterator]
      (loop [entries []]
        (if (or (= 64 (count entries)) (not (.hasNext iterator)))
          entries
          (let [name (.getFileName ^Path (.next iterator))]
            (recur (if (str/starts-with? (str name) stage-prefix) entries
                       (conj entries {:name (str name) :long-name (str name)
                                      :attrs (attr-map (attributes stream name))})))))))))

(defrecord RootFS [root stream stage stage-stream lock closed]
  Closeable
  (close [_]
    (locking lock
      (when (compare-and-set! closed false true)
        (try (.close ^SecureDirectoryStream stage-stream)
             (finally
               (try (.deleteDirectory ^SecureDirectoryStream stream (.getFileName ^Path stage))
                    (finally (.close ^SecureDirectoryStream stream))))))))
  Backend
  (stat-path [_ path follow?]
    (locking lock
      (with-parent stream (components path)
        (fn [directory name]
          (let [attrs (attributes directory name)]
            (when (and follow? (.isSymbolicLink attrs))
              (denied! "Symlink traversal is disabled"))
            (attr-map attrs))))))
  (open-path [_ path flags attrs]
    (locking lock
      (let [read? (bit-test flags 0) write? (bit-test flags 1)
            append? (bit-test flags 2) create? (bit-test flags 3)
            truncate? (bit-test flags 4) exclusive? (bit-test flags 5)]
        (when (or (not (zero? (bit-and flags 4294967232)))
                  (not (or read? write?))
                  (and (or append? truncate? create?) (not write?))
                  (and exclusive? (not create?)))
          (throw (ex-info "Invalid OPEN flags" {:sftp/status :bad-message})))
        (with-parent stream (non-root (components path))
          (fn [^SecureDirectoryStream directory name]
            (try
              (let [existing (attributes directory name)]
                (when-not (.isRegularFile existing)
                  (denied! "Only regular files may be opened")))
              (catch NoSuchFileException _))
            {:channel (.newByteChannel directory name
                                       (cond-> #{LinkOption/NOFOLLOW_LINKS}
                                         read? (conj StandardOpenOption/READ)
                                         write? (conj StandardOpenOption/WRITE)
                                         create? (conj (if exclusive? StandardOpenOption/CREATE_NEW
                                                           StandardOpenOption/CREATE))
                                         truncate? (conj StandardOpenOption/TRUNCATE_EXISTING))
                                       (creation-attrs attrs 420))
             :read? read? :write? write? :append? append?})))))
  (open-directory [_ path]
    (locking lock
      (with-parent stream (components path)
        (fn [directory name]
          (let [child (child-directory directory name)]
            (->Directory child (.iterator child) (atom false)))))))
  (mkdir-path! [_ path attrs]
    (locking lock
      (let [parts (non-root (components path))
            permissions (creation-attrs attrs 493)]
        (with-parent stream parts
          (fn [^SecureDirectoryStream directory name]
            (absent! directory name)
            ;; Stage privately, then rename through pinned directory handles.
            (let [temporary (Files/createTempDirectory ^Path stage "dir-" permissions)
                  temporary-name (.getFileName temporary)
                  moved (atom false)]
              (try
                (.move ^SecureDirectoryStream stage-stream temporary-name directory name)
                (reset! moved true)
                (finally (when-not @moved
                           (.deleteDirectory ^SecureDirectoryStream stage-stream temporary-name))))))))))
  (remove-path! [_ path directory?]
    (locking lock
      (with-parent stream (non-root (components path))
        (fn [^SecureDirectoryStream directory name]
          (if directory? (.deleteDirectory directory name) (.deleteFile directory name))))))
  (rename-path! [_ from to]
    (locking lock
      (with-parent stream (non-root (components from))
        (fn [^SecureDirectoryStream source source-name]
          (with-parent stream (non-root (components to))
            (fn [^SecureDirectoryStream destination destination-name]
              (absent! destination destination-name)
              (.move source source-name destination destination-name))))))))

(defn filesystem
  "Open a confined POSIX root. Providers without SecureDirectoryStream fail closed."
  [root]
  (let [^Path root-path (if (instance? Path root) root (.toPath (io/file root)))
        path (.toRealPath root-path (make-array LinkOption 0))
        stream (Files/newDirectoryStream path)]
    (when-not (instance? SecureDirectoryStream stream)
      (.close stream)
      (throw (UnsupportedOperationException. "SecureDirectoryStream is required")))
    (try
      (let [stage (Files/createTempDirectory path stage-prefix (creation-attrs {:permissions 448} 448))]
        (try
          (->RootFS path stream stage (child-directory stream (.getFileName stage)) (Object.) (atom false))
          (catch Throwable error
            (Files/delete stage)
            (throw error))))
      (catch Throwable error (.close stream) (throw error)))))
