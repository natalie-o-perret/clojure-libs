(ns clojure-libs.protocols.torrent.peer
  (:refer-clojure :exclude [ints])
  (:require [clojure-libs.protocols.torrent.bencode :as b])
  (:import [java.io DataInputStream DataOutputStream InputStream OutputStream]
           [java.net Socket SocketTimeoutException]
           [java.nio ByteBuffer]
           [java.util Arrays]))

(def max-message-size (* 4 1024 1024))
(def block-size 16384)
(def message-ids {:choke 0 :unchoke 1 :interested 2 :not-interested 3 :have 4
                  :bitfield 5 :request 6 :piece 7 :cancel 8})
(def id-messages (into {} (map (fn [[k v]] [v k]) message-ids)))

(defn uint32 [n]
  (when-not (and (integer? n) (<= 0 n 4294967295)) (b/fail "Invalid uint32 wire value"))
  n)

(defn- ints ^bytes [numbers]
  (let [buffer (ByteBuffer/allocate (* 4 (count numbers)))]
    (doseq [n numbers] (.putInt buffer (unchecked-int (uint32 n))))
    (.array buffer)))

(defn- read-ints [^bytes payload n]
  (let [buffer (ByteBuffer/wrap payload)]
    (vec (repeatedly n #(Integer/toUnsignedLong (.getInt buffer))))))

(defn format-have [index] (ints [index]))
(defn parse-have [^bytes payload]
  (when-not (= 4 (alength payload)) (b/fail "Have payload must be 4 bytes"))
  (first (read-ints payload 1)))

(defn format-request [index begin length]
  (doseq [n [index begin length]] (uint32 n))
  (when-not (and (<= 1 length block-size) (<= (+ begin length) 4294967296))
    (b/fail "Request block must be 1 to 16384 bytes without offset overflow"))
  (ints [index begin length]))

(defn parse-request [^bytes payload]
  (when-not (= 12 (alength payload)) (b/fail "Request payload must be 12 bytes"))
  (let [[index begin length] (read-ints payload 3)]
    (format-request index begin length)
    {:index index :begin begin :length length}))

(defn format-piece [index begin ^bytes data]
  (format-request index begin (alength data))
  (let [buffer (ByteBuffer/allocate (+ 8 (alength data)))]
    (.put buffer (ints [index begin])) (.put buffer data) (.array buffer)))

(defn parse-piece [^bytes payload]
  (when-not (<= 9 (alength payload) (+ 8 block-size)) (b/fail "Invalid piece payload length"))
  (let [[index begin] (read-ints payload 2)
        data (Arrays/copyOfRange payload 8 (alength payload))]
    (format-request index begin (alength data))
    {:index index :begin begin :data data}))

(defn- validate-message [{:keys [id payload]}]
  (when-not (and (contains? message-ids id) (bytes? payload)
                 (<= (inc (alength ^bytes payload)) max-message-size))
    (b/fail "Unknown or oversized peer message"))
  (case id
    (:choke :unchoke :interested :not-interested)
    (when-not (zero? (alength ^bytes payload)) (b/fail "Control message must have no payload"))
    :have (parse-have payload)
    (:request :cancel) (parse-request payload)
    :piece (parse-piece payload)
    :bitfield nil))

(defn read-message [^InputStream input]
  (let [in (DataInputStream. input)
        length (Integer/toUnsignedLong (.readInt in))]
    (when (> length max-message-size) (b/fail "Peer message exceeds 4 MiB"))
    (when (pos? length)
      (let [id (get id-messages (.readUnsignedByte in))
            payload (byte-array (dec length))
            message {:id id :payload payload}]
        (.readFully in payload)
        (validate-message message)
        message))))

(defn write-message
  "Write nil as a keepalive, otherwise a map with a keyword ID and byte payload."
  [^OutputStream output message]
  (let [out (DataOutputStream. output)]
    (if (nil? message)
      (.writeInt out 0)
      (let [message (update message :payload #(or % (byte-array 0)))
            payload (:payload message)]
        (validate-message message)
        (.writeInt out (inc (alength ^bytes payload)))
        (.writeByte out (get message-ids (:id message)))
        (.write out ^bytes payload)))
    (.flush out)))

(defn handshake-bytes ^bytes [info-hash peer-id]
  (doseq [data [info-hash peer-id]]
    (when-not (and (bytes? data) (= 20 (alength ^bytes data))) (b/fail "Handshake hashes and IDs must be 20 bytes")))
  (let [buffer (ByteBuffer/allocate 68)]
    (.put buffer (byte 19)) (.put buffer (b/bytes "BitTorrent protocol"))
    (.put buffer (byte-array 8)) (.put buffer ^bytes info-hash) (.put buffer ^bytes peer-id)
    (.array buffer)))

(defn read-handshake [^InputStream input ^bytes expected-hash]
  (when-not (= 20 (alength expected-hash)) (b/fail "Info hash must be 20 bytes"))
  (let [data (byte-array 68)]
    (.readFully (DataInputStream. input) data)
    (when-not (and (= 19 (aget data 0))
                   (Arrays/equals (b/bytes "BitTorrent protocol") (Arrays/copyOfRange data 1 20))
                   (Arrays/equals expected-hash (Arrays/copyOfRange data 28 48)))
      (b/fail "Invalid peer handshake or info hash mismatch"))
    {:peer-id (Arrays/copyOfRange data 48 68) :reserved (Arrays/copyOfRange data 20 28)}))

(defn deadline-input
  "Keep one absolute deadline across short reads, including a trickled frame."
  [^Socket socket deadline check!]
  (let [input (.getInputStream socket)
        prepare! (fn []
                   (check!)
                   (let [remaining (- deadline (System/nanoTime))]
                     (when-not (pos? remaining) (throw (SocketTimeoutException. "Peer progress timed out")))
                     (.setSoTimeout socket (int (min Integer/MAX_VALUE (max 1 (quot remaining 1000000)))))))]
    (proxy [InputStream] []
      (read
        ([] (prepare!) (.read input))
        ([data offset length] (prepare!) (.read input data offset length))))))

(defn handshake [^Socket socket info-hash peer-id]
  (let [previous (.getSoTimeout socket)]
    (try
      (.setSoTimeout socket 3000)
      (.write (.getOutputStream socket) (handshake-bytes info-hash peer-id))
      (.flush (.getOutputStream socket))
      (read-handshake (deadline-input socket (+ (System/nanoTime) 3000000000) (fn [])) info-hash)
      (finally (.setSoTimeout socket previous)))))
