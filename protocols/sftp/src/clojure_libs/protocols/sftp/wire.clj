(ns clojure-libs.protocols.sftp.wire
  "Bounded SFTP version 3 framing and binary codecs."
  (:refer-clojure :exclude [read-string])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream DataInputStream
            DataOutputStream InputStream OutputStream]
           [java.nio.charset CodingErrorAction StandardCharsets]
           [java.nio ByteBuffer]))

(def version 3)
(def max-packet-length (* 1024 1024))
(def max-data-length (* 32 1024))
(def types {:init 1 :version 2 :open 3 :close 4 :read 5 :write 6 :lstat 7
            :fstat 8 :setstat 9 :fsetstat 10 :opendir 11 :readdir 12 :remove 13
            :mkdir 14 :rmdir 15 :realpath 16 :stat 17 :rename 18 :readlink 19
            :symlink 20 :status 101 :handle 102 :data 103 :name 104 :attrs 105
            :extended 200 :extended-reply 201})
(def open-flags {:read 1 :write 2 :append 4 :create 8 :truncate 16 :exclusive 32})
(def statuses {:ok 0 :eof 1 :no-such-file 2 :permission-denied 3 :failure 4
               :bad-message 5 :no-connection 6 :connection-lost 7 :unsupported 8})
(def attribute-flags {:size 1 :uid-gid 2 :permissions 4 :times 8 :extended 2147483648})

(defn invalid! [message]
  (throw (ex-info message {:sftp/status :bad-message})))

(defn reader ^DataInputStream [^bytes data]
  (DataInputStream. (ByteArrayInputStream. data)))

(defn encode "Build a payload with a DataOutputStream callback." ^bytes [f]
  (let [buffer (ByteArrayOutputStream.)]
    (f (DataOutputStream. buffer))
    (.toByteArray buffer)))

(defn read-u32 [^DataInputStream in]
  (Integer/toUnsignedLong (.readInt in)))

(defn write-u32! [^DataOutputStream out value]
  (when-not (and (integer? value) (<= 0 value 4294967295))
    (invalid! "uint32 out of range"))
  (.writeInt out (unchecked-int value)))

(defn read-u64 [^DataInputStream in]
  (let [value (.readLong in)]
    (if (neg? value) (+' value 18446744073709551616N) value)))

(defn write-u64! [^DataOutputStream out value]
  (when-not (and (integer? value) (<= 0 value 18446744073709551615N))
    (invalid! "uint64 out of range"))
  (.writeLong out (unchecked-long value)))

(defn read-bytes ^bytes [^DataInputStream in]
  (let [length (read-u32 in)]
    (when (or (> length max-packet-length) (> length (.available in)))
      (invalid! "Truncated or oversized string"))
    (let [data (byte-array length)]
      (.readFully in data)
      data)))

(defn write-bytes! [^DataOutputStream out ^bytes data]
  (when (> (alength data) max-packet-length)
    (invalid! "Oversized string"))
  (write-u32! out (alength data))
  (.write out data))

(defn read-string [in]
  (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPORT)
                  (.onUnmappableCharacter CodingErrorAction/REPORT))
                (ByteBuffer/wrap (read-bytes in)))))

(defn write-string! [out ^String value]
  (write-bytes! out (.getBytes value StandardCharsets/UTF_8)))

(defn finish! [^DataInputStream in]
  (when (pos? (.available in)) (invalid! "Trailing payload bytes")))

(defn read-packet
  "Read one bounded frame. Return nil only for EOF before its length prefix."
  [^InputStream in]
  (let [first-byte (.read in)]
    (when-not (= -1 first-byte)
      (let [header (byte-array 4)
            data-in (DataInputStream. in)]
        (aset-byte header 0 (unchecked-byte first-byte))
        (.readFully data-in header 1 3)
        (let [length (read-u32 (reader header))]
          (when-not (<= 1 length max-packet-length)
            (invalid! "Invalid packet length"))
          (let [packet-type (.readUnsignedByte data-in)
                payload (byte-array (dec length))]
            (.readFully data-in payload)
            {:type packet-type :payload payload}))))))

(defn write-packet! [^OutputStream out packet-type ^bytes payload]
  (when-not (<= 0 packet-type 255) (invalid! "Invalid packet type"))
  (let [length (inc (alength payload))]
    (when (> length max-packet-length) (invalid! "Oversized packet"))
    (let [data-out (DataOutputStream. out)]
      (write-u32! data-out length)
      (.writeByte data-out packet-type)
      (.write data-out payload)
      (.flush data-out))))

(defn read-attrs [in]
  (let [flags (read-u32 in)]
    (when-not (zero? (bit-and flags 2147483632))
      (invalid! "Unknown v3 attribute flags"))
    (cond-> {}
      (bit-test flags 0) (assoc :size (read-u64 in))
      (bit-test flags 1) (assoc :uid (read-u32 in) :gid (read-u32 in))
      (bit-test flags 2) (assoc :permissions (read-u32 in))
      (bit-test flags 3) (assoc :atime (read-u32 in) :mtime (read-u32 in))
      (bit-test flags 31)
      (assoc :extended
             (let [count (read-u32 in)]
               (when (> count (quot (.available ^DataInputStream in) 8))
                 (invalid! "Invalid extended attribute count"))
               (vec (repeatedly count #(vector (read-bytes in) (read-bytes in)))))))))

(defn write-attrs! [out attrs]
  (doseq [[a b] [[:uid :gid] [:atime :mtime]]]
    (when (not= (contains? attrs a) (contains? attrs b))
      (invalid! (str "Attributes must pair " a " and " b))))
  (let [flags (reduce bit-or 0
                      (for [[key flag] [[:size 1] [:uid 2] [:permissions 4]
                                        [:atime 8] [:extended 2147483648]]
                            :when (contains? attrs key)] flag))]
    (write-u32! out flags)
    (when (bit-test flags 0) (write-u64! out (:size attrs)))
    (when (bit-test flags 1)
      (write-u32! out (:uid attrs)) (write-u32! out (:gid attrs)))
    (when (bit-test flags 2) (write-u32! out (:permissions attrs)))
    (when (bit-test flags 3)
      (write-u32! out (:atime attrs)) (write-u32! out (:mtime attrs)))
    (when (bit-test flags 31)
      (write-u32! out (count (:extended attrs)))
      (doseq [[kind data] (:extended attrs)]
        (write-bytes! out kind) (write-bytes! out data)))))

(defn write-status! [out id status message]
  (write-u32! out id)
  (write-u32! out (if (keyword? status) (get statuses status) status))
  (write-string! out message)
  (write-string! out ""))

(defn read-status [in]
  {:code (read-u32 in) :message (read-string in) :language (read-string in)})

(defn request-id-source []
  (let [counter (atom 0)]
    #(swap! counter (fn [id] (if (= id 4294967295) 1 (inc id))))))
