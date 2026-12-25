(ns clojure-libs.protocols.torrent.metainfo
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Arrays HexFormat]))

(def max-piece-size (* 64 1024 1024))
(defn sha1 ^bytes [^bytes data] (.digest (MessageDigest/getInstance "SHA-1") data))
(defn hash-string [^bytes hash] (.formatHex (HexFormat/of) hash))

(defn safe-part [part]
  (when-not (and (string? part) (not (str/blank? part))
                 (not (#{"." ".."} part))
                 (not (re-find #"[\x00-\x1f\x7f/\\:]" part))
                 (not (str/ends-with? part ".")) (not (str/ends-with? part " ")))
    (b/fail "Unsafe torrent path component"))
  part)

(defn- length-value [x]
  (when-not (and (integer? x) (<= 0 x Long/MAX_VALUE))
    (b/fail "Invalid torrent file length"))
  x)

(defn total-length [info]
  (if (contains? info :files)
    (reduce (fn [total f]
              (let [n (length-value (:length f))]
                (when (> n (- Long/MAX_VALUE total)) (b/fail "Torrent total length overflows int64"))
                (+ total n))) 0 (:files info))
    (length-value (:length info))))

(defn validate-info [info]
  (safe-part (:name info))
  (when-not (and (integer? (:piece-length info)) (<= 1 (:piece-length info) max-piece-size))
    (b/fail "Torrent piece length must be between 1 byte and 64 MiB"))
  (when (= (contains? info :length) (contains? info :files))
    (b/fail "Torrent info must have exactly one of length or files"))
  (when (contains? info :files)
    (when-not (and (vector? (:files info)) (seq (:files info))) (b/fail "Empty or invalid torrent files"))
    (doseq [file (:files info)]
      (when-not (and (vector? (:path file)) (seq (:path file))) (b/fail "Empty torrent file path"))
      (doseq [part (:path file)] (safe-part part)))
    (let [paths (set (map :path (:files info)))]
      (when-not (= (count paths) (count (:files info))) (b/fail "Duplicate torrent file path"))
      (doseq [path paths n (range 1 (count path))]
        (when (contains? paths (subvec path 0 n)) (b/fail "Torrent file/directory path conflict")))))
  (let [total (total-length info)
        expected (if (zero? total) 0 (inc (quot (dec total) (:piece-length info))))]
    (when-not (and (vector? (:pieces info)) (= expected (count (:pieces info)))
                   (every? #(and (bytes? %) (= 20 (alength ^bytes %))) (:pieces info)))
      (b/fail "Torrent piece hashes do not match total length")))
  info)

(defn- parse-info [dictionary]
  (when-not (map? dictionary) (b/fail "Torrent info must be a dictionary"))
  (let [pieces (b/lookup dictionary "pieces")
        files (b/lookup dictionary "files")
        length (b/lookup dictionary "length")]
    (when-not (and (bytes? pieces) (zero? (mod (alength ^bytes pieces) 20)))
      (b/fail "Torrent pieces must be a byte string with 20 bytes per hash"))
    (when (and (contains? dictionary (b/key "files")) (not (vector? files)))
      (b/fail "Torrent files must be a list"))
    (validate-info
     (cond-> {:name (safe-part (b/text (b/lookup dictionary "name")))
              :piece-length (b/lookup dictionary "piece length")
              :pieces (mapv #(Arrays/copyOfRange ^bytes pieces (int %) (int (+ % 20)))
                            (range 0 (alength ^bytes pieces) 20))}
       (contains? dictionary (b/key "length")) (assoc :length length)
       (contains? dictionary (b/key "files"))
       (assoc :files
              (mapv (fn [file]
                      (when-not (map? file) (b/fail "Torrent file must be a dictionary"))
                      (let [path (b/lookup file "path")]
                        (when-not (vector? path) (b/fail "Torrent file path must be a list"))
                        {:length (b/lookup file "length") :path (mapv b/text path)})) files))))))

(defn trackers [meta]
  (vec (distinct (remove str/blank? (map str/trim (cons (or (:announce meta) "")
                                                        (mapcat identity (:announce-list meta))))))))

(defn decode [source]
  (let [{:keys [value data spans]} (b/decode-document source)
        [start end] (get spans (b/key "info"))]
    (when-not (and (map? value) start) (b/fail "Torrent has no info dictionary"))
    (let [raw (Arrays/copyOfRange ^bytes data (int start) (int end))
          optional-text (fn [k] (when-let [v (b/lookup value k)] (b/text v)))
          tiers (b/lookup value "announce-list")]
      (when (and tiers (not (and (vector? tiers) (every? vector? tiers))))
        (b/fail "Invalid announce-list"))
      (when-let [date (b/lookup value "creation date")]
        (when-not (integer? date) (b/fail "Creation date must be an integer")))
      {:info (parse-info (b/lookup value "info"))
       :info-bytes raw :info-hash (sha1 raw)
       :announce (optional-text "announce")
       :announce-list (mapv #(mapv b/text %) tiers)
       :comment (optional-text "comment") :created-by (optional-text "created by")
       :creation-date (b/lookup value "creation date")})))

(defn validate [meta]
  (validate-info (:info meta))
  (when-not (and (bytes? (:info-hash meta)) (= 20 (alength ^bytes (:info-hash meta))))
    (b/fail "Info hash must be 20 bytes"))
  (when-let [raw (:info-bytes meta)]
    (let [original (parse-info (b/decode raw))]
      (when-not (and (Arrays/equals ^bytes (:info-hash meta) (sha1 raw))
                     (= (dissoc (:info meta) :pieces) (dissoc original :pieces))
                     (= (mapv hash-string (:pieces (:info meta))) (mapv hash-string (:pieces original))))
        (b/fail "Metainfo no longer matches its original info dictionary"))))
  meta)
