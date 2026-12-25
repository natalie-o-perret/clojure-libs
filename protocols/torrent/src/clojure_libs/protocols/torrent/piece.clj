(ns clojure-libs.protocols.torrent.piece
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.peer :as peer])
  (:import [java.util Arrays]))

(def block-size peer/block-size)

(defn create [index hash length]
  (peer/uint32 index)
  (when-not (and (integer? length) (<= 1 length metainfo/max-piece-size)
                 (bytes? hash) (= 20 (alength ^bytes hash)))
    (b/fail "Invalid piece length or hash"))
  {:index index :length length :hash (aclone ^bytes hash) :data (byte-array length)
   :blocks (atom (vec (repeat (quot (+ length (dec block-size)) block-size) :missing)))})

(defn complete? [state] (every? #{:received} @(:blocks state)))

(defn next-request!
  "Reserve the next missing block. State is owned by a single peer session."
  [{:keys [index length blocks]}]
  (when-let [i (first (keep-indexed (fn [i status] (when (= status :missing) i)) @blocks))]
    (swap! blocks assoc i :requested)
    {:index index :begin (* i block-size) :length (min block-size (- length (* i block-size)))}))

(defn reset-requests! [state]
  (swap! (:blocks state) #(mapv (fn [status] (if (= status :requested) :missing status)) %)))

(defn store! [{:keys [length blocks data]} begin ^bytes block]
  (when-not (and (integer? begin) (<= 0 begin) (< begin length) (zero? (mod begin block-size))
                 (= (alength block) (min block-size (- length begin))))
    (b/fail "Invalid piece block offset or size"))
  (let [i (quot begin block-size)]
    (when-not (= :received (nth @blocks i))
      (System/arraycopy block 0 data begin (alength block))
      (swap! blocks assoc i :received))))

(defn verified-data ^bytes [state]
  (when-not (complete? state) (b/fail "Piece is incomplete"))
  (when-not (Arrays/equals ^bytes (:hash state) (metainfo/sha1 (:data state)))
    (b/fail (str "Piece " (:index state) " hash mismatch")))
  (aclone ^bytes (:data state)))
