(ns clojure-libs.protocols.torrent.output
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.download :as download]
            [clojure-libs.protocols.torrent.metainfo :as metainfo])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file CopyOption Files LinkOption NoSuchFileException OpenOption Path Paths
            StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes FileAttribute PosixFilePermissions]
           [java.security MessageDigest]
           [java.util Arrays]))

(def nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(defn path ^Path [x] (if (instance? Path x) x (Paths/get (str x) (make-array String 0))))
(defn- attributes ^BasicFileAttributes [^Path p]
  (Files/readAttributes p BasicFileAttributes nofollow))

(defn- absent! [^Path p]
  (try (attributes p) (b/fail (str "Output already exists: " p))
       (catch NoSuchFileException _ nil)))

(defn- safe-parents! [^Path p]
  (loop [current (.getRoot p) parts (seq p)]
    (let [attrs (attributes current)]
      (when-not (.isDirectory attrs) (b/fail "Output parent must be a real directory, not a symlink")))
    (when-let [part (first parts)] (recur (.resolve current ^Path part) (next parts))))
  p)

(defn- private-attributes [^Path parent permissions]
  (if (.supportsFileAttributeView (Files/getFileStore parent) "posix")
    (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                (PosixFilePermissions/fromString permissions))])
    (make-array FileAttribute 0)))

(defn- identity! [^Path p expected directory?]
  (let [attrs (attributes p)]
    (when-not (and (= expected (.fileKey attrs))
                   (if directory? (.isDirectory attrs) (.isRegularFile attrs)))
      (b/fail "Temporary output changed while downloading"))
    attrs))

(defn- delete-tree! [^Path p]
  (with-open [paths (Files/walk p (make-array java.nio.file.FileVisitOption 0))]
    (doseq [entry (reverse (sort-by #(.getNameCount ^Path %) (iterator-seq (.iterator paths))))]
      (Files/delete ^Path entry))))

(defn- staging [temporary multi?]
  {:temporary temporary :multi? multi? :state (volatile! :new) :owner (volatile! nil)})

(defn- cleanup! [{:keys [temporary multi? state owner] :as staging}]
  (locking staging
    (when (#{:new :active} @state)
      (vreset! state :removed)
      (when-let [^BasicFileAttributes attrs @owner]
        (identity! temporary (.fileKey attrs) multi?)
        (delete-tree! temporary)))))

(defn- create-store [meta ^Path temporary {:keys [state owner] :as staging}]
  (let [multi? (contains? (:info meta) :files)
        parent (.getParent temporary)
        entries (if multi? (:files (:info meta)) [{:path [] :length (:length (:info meta))}])]
    (locking staging
      (when-not (= :new @state) (b/fail "Torrent output was cancelled during staging"))
      (if multi?
        (Files/createDirectory temporary (private-attributes parent "rwx------"))
        (Files/createFile temporary (private-attributes parent "rw-------")))
      (vreset! owner (attributes temporary))
      (vreset! state :active))
    {:root-key (.fileKey ^BasicFileAttributes @owner) :multi? multi?
     :files
     (loop [files [] offset 0 entries entries]
       (if-let [entry (first entries)]
         (let [file (locking staging
                      (when-not (= :active @state) (b/fail "Torrent output was cancelled during staging"))
                      (let [p (reduce (fn [^Path p part] (.resolve p ^String part)) temporary (:path entry))]
                        (when multi?
                          (Files/createDirectories (.getParent p) (private-attributes parent "rwx------"))
                          (safe-parents! (.getParent p))
                          (Files/createFile p (private-attributes parent "rw-------")))
                        {:path p :start offset :end (+ offset (:length entry))
                         :key (.fileKey (attributes p))}))]
           (recur (conj files file) (+ offset (:length entry)) (next entries)))
         files))}))

(defn- file-at [files offset]
  (loop [low 0 high (count files)]
    (if (< low high)
      (let [middle (quot (+ low high) 2)]
        (if (<= (:end (nth files middle)) offset)
          (recur (inc middle) high)
          (recur low middle)))
      (nth files low))))

(defn- write-at! [store ^Path temporary total ^bytes data offset]
  (when-not (and (integer? offset) (<= 0 offset total) (<= (alength data) (- total offset)))
    (b/fail "Piece write exceeds torrent output"))
  (identity! temporary (:root-key store) (:multi? store))
  (loop [offset offset consumed 0 files (:files store)]
    (when (< consumed (alength data))
      (let [{:keys [path start end key]} (file-at files offset)
            amount (min (- end offset) (- (alength data) consumed))]
        (safe-parents! (.getParent ^Path path))
        (identity! path key false)
        (with-open [channel (FileChannel/open ^Path path
                                              (into-array OpenOption [StandardOpenOption/WRITE LinkOption/NOFOLLOW_LINKS]))]
          (let [buffer (ByteBuffer/wrap data consumed amount)]
            (loop [position (- offset start)]
              (when (.hasRemaining buffer)
                (let [n (.write channel buffer position)]
                  (when-not (pos? n) (b/fail "Short output write"))
                  (recur (+ position n))))))
          (.force channel true))
        (recur (+ offset amount) (+ consumed amount) files)))))

(defn- verify-store! [store info]
  (let [digest (MessageDigest/getInstance "SHA-1")
        piece-length (:piece-length info)
        total (metainfo/total-length info)
        position (volatile! 0)
        buffer (byte-array 8192)]
    (doseq [{:keys [path start end key]} (:files store)]
      (safe-parents! (.getParent ^Path path))
      (when-not (= (- end start) (.size (identity! path key false)))
        (b/fail "Temporary output has an unexpected length"))
      (with-open [channel (FileChannel/open ^Path path
                                            (into-array OpenOption [StandardOpenOption/READ LinkOption/NOFOLLOW_LINKS]))]
        (loop [remaining (- end start)]
          (when (pos? remaining)
            (let [piece-index (quot @position piece-length)
                  piece-end (min total (* (inc piece-index) piece-length))
                  amount (min remaining (- piece-end @position) (alength buffer))
                  view (ByteBuffer/wrap buffer 0 amount)
                  n (.read channel view)]
              (when-not (pos? n) (b/fail "Short output read during verification"))
              (.update digest buffer 0 n)
              (vswap! position + n)
              (when (= @position piece-end)
                (when-not (Arrays/equals ^bytes (nth (:pieces info) piece-index) (.digest digest))
                  (b/fail "Stored piece hash mismatch")))
              (recur (- remaining n)))))))))

(defn download!
  "Download into destination.part, then atomically publish a verified file or tree."
  ([meta destination] (download! meta destination {}))
  ([meta destination options]
   (metainfo/validate meta)
   (let [destination (.normalize (.toAbsolutePath (path destination)))
         parent (.getParent destination)]
     (when (nil? parent) (b/fail "Cannot replace a filesystem root"))
     (safe-parents! parent)
     (absent! destination)
     (let [temporary (.resolveSibling destination (str (.getFileName destination) ".part"))
           staging (staging temporary (contains? (:info meta) :files))
           state (:state staging)
           runtime (Runtime/getRuntime)
           shutdown (Thread. ^Runnable (fn [] (try (cleanup! staging) (catch Exception _ nil))) "torrent-output-cleanup")]
       (try
         (.addShutdownHook runtime shutdown)
         (let [store (create-store meta temporary staging)
               result (download/download! meta #(write-at! store temporary (metainfo/total-length (:info meta)) %1 %2)
                                          options)]
           (safe-parents! parent)
           (identity! temporary (:root-key store) (:multi? store))
           (verify-store! store (:info meta))
           (locking staging
             (when-not (= :active @state) (b/fail "Torrent output was cancelled during shutdown"))
             (absent! destination)
              ;; shortcut: JDK atomic moves cannot exclude hostile concurrent writers, use a private output directory until native no-replace moves are available.
             (Files/move temporary destination (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
             (vreset! state :published))
           (assoc result :destination (str destination)))
         (finally
           (try (.removeShutdownHook runtime shutdown) (catch Exception _ nil))
           (cleanup! staging)))))))
