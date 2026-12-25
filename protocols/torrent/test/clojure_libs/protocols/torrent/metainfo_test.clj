(ns clojure-libs.protocols.torrent.metainfo-test
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.fixture :as fixture]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure.test :refer [deftest is]])
  (:import [java.io ByteArrayInputStream]
           [java.util Arrays]))

(def minimal {"name" "empty" "length" 0 "piece length" 16384 "pieces" (byte-array 0)})
(defn decode-info [info] (metainfo/decode (b/encode {"info" info})))

(deftest exact-info-bytes-and-binary-hash
  (let [info (assoc minimal [0 255] (byte-array (map unchecked-byte [255 128 0 32])))
        raw (b/encode info)
        encoded (b/encode {"info" info "comment" "test" "created by" "fixture" "creation date" 42
                           "announce" " http://one/announce "
                           "announce-list" [["http://one/announce"] ["http://two/announce" " "]]})
        parsed (metainfo/decode (ByteArrayInputStream. encoded))]
    (is (Arrays/equals raw (:info-bytes parsed)))
    (is (Arrays/equals (metainfo/sha1 raw) (:info-hash parsed)))
    (is (= ["http://one/announce" "http://two/announce"] (metainfo/trackers parsed)))
    (is (= "test" (:comment parsed)))
    (is (= "fixture" (:created-by parsed)))
    (is (= 42 (:creation-date parsed)))
    (is (= 40 (count (metainfo/hash-string (:info-hash parsed)))))
    (is (= parsed (metainfo/validate parsed)))
    (is (thrown? Exception (metainfo/validate (assoc-in parsed [:info :name] "changed"))))
    (is (thrown? Exception (metainfo/validate (assoc parsed :info-hash (byte-array 20)))))))

(deftest single-and-multifile
  (let [data (b/bytes "abcdefg")
        options {:name "bundle" :piece-length 4
                 :files [{:path ["a"] :length 3} {:path ["sub" "b"] :length 4}]}
        parsed (metainfo/decode (fixture/torrent-bytes data "http://localhost/announce" options))]
    (is (= 7 (metainfo/total-length (:info parsed)))))
  (let [parsed (decode-info (assoc minimal "length" 3 "pieces" (byte-array 20)))]
    (is (= 1 (count (:pieces (:info parsed)))))
    (is (= 3 (metainfo/total-length (:info parsed)))))
  (is (= 0 (metainfo/total-length (:info (decode-info minimal))))))

(deftest invalid-metadata
  (doseq [info [(dissoc minimal "name") (assoc minimal "name" "") (dissoc minimal "pieces")
                (assoc minimal "pieces" "abc") (assoc minimal "pieces" 1)
                (dissoc minimal "piece length") (assoc minimal "piece length" 0)
                (assoc minimal "piece length" (inc metainfo/max-piece-size))
                (assoc minimal "piece length" "x") (assoc minimal "length" -1)
                (assoc minimal "length" "0") (dissoc minimal "length")
                (assoc minimal "files" []) (assoc (dissoc minimal "length") "files" [])
                (assoc minimal "length" 3) (assoc minimal "pieces" (byte-array 20))
                (assoc (dissoc minimal "length") "files" "bad")
                (assoc (dissoc minimal "length") "files" ["bad"])
                (assoc (dissoc minimal "length") "files" [{"length" 0 "path" []}])
                (assoc (dissoc minimal "length") "files" [{"length" 0 "path" [1]}])
                (assoc (dissoc minimal "length") "files" [{"length" -1 "path" ["a"]}])
                (assoc (dissoc minimal "length") "files" [{"length" Long/MAX_VALUE "path" ["a"]}
                                                          {"length" 1 "path" ["b"]}])
                (assoc (dissoc minimal "length") "files" [{"length" 0 "path" ["a"]}
                                                          {"length" 0 "path" ["a"]}])
                (assoc (dissoc minimal "length") "files" [{"length" 0 "path" ["a"]}
                                                          {"length" 0 "path" ["a" "b"]}])]]
    (is (thrown? Exception (decode-info info))))
  (doseq [name ["." ".." "../escape" "/absolute" "a/b" "a\\b" "C:escape" "a\u0000b" "a\nb" "x." "x "]]
    (is (thrown? Exception (decode-info (assoc minimal "name" name))))
    (is (thrown? Exception
                 (decode-info (assoc (dissoc minimal "length") "files" [{"length" 0 "path" [name]}])))))
  (doseq [value [1 {} {"info" 1} {"info" minimal "announce-list" [1]}
                 {"info" minimal "creation date" "not an integer"}]]
    (is (thrown? Exception (metainfo/decode (b/encode value)))))
  (is (thrown? Exception (metainfo/decode (str (String. (b/encode {"info" minimal}) "UTF-8") "i1e")))))
