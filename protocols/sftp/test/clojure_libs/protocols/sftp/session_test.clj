(ns clojure-libs.protocols.sftp.session-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.test-support :as support]
            [clojure-libs.protocols.sftp.server :as server]
            [clojure-libs.protocols.sftp.wire :as wire])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream Closeable IOException]
           [java.nio.file Files]))

(deftest binary-roundtrip-file-operations-and-shutdown
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (support/session!
       fs
       (fn [connection]
         (client/mkdir! connection "/donn\u00e9es" {:permissions 448})
         (let [data (byte-array (map unchecked-byte (take 100003 (cycle (range 256)))))
               out (ByteArrayOutputStream.)]
           (client/upload! connection "/donn\u00e9es/binary" (ByteArrayInputStream. data))
           (client/download! connection "/donn\u00e9es/binary" out)
           (is (= (seq data) (seq (.toByteArray out))))
           (is (= 100003 (:size (client/stat connection "/donn\u00e9es/binary"))))
           (is (= 32768 (bit-and 61440 (:permissions (client/stat connection "/donn\u00e9es/binary"))))))
         (with-open [file (client/open connection "/donn\u00e9es/binary")]
           (is (= {:size 100003} (client/fstat file)))
           (client/seek! file 255)
           (is (= [-1 0 1] (vec (client/read! file 3))))
           (is (= [-1 0] (vec (client/read-at! file 255 2))))
           (client/seek! file 100003)
           (is (nil? (client/read! file 1)))
           (is (= 3 (support/remote-code #(client/write! file (byte-array [3]))))))
         (client/rename! connection "/donn\u00e9es/binary" "/donn\u00e9es/renamed")
         (is (= ["renamed"] (mapv :name (client/read-dir connection "/donn\u00e9es"))))
         (with-open [file (client/append connection "/donn\u00e9es/renamed")]
           (client/seek! file 0)
           (client/write! file (byte-array [-1 0])))
         (is (= 100005 (:size (client/stat connection "/donn\u00e9es/renamed"))))
         (is (= 2 (support/remote-code #(client/stat connection "/donn\u00e9es/missing"))))
         (is (= 4 (support/remote-code #(client/rmdir! connection "/donn\u00e9es"))))
         (is (= 4 (support/remote-code #(client/remove! connection "/donn\u00e9es"))))
         (client/remove! connection "/donn\u00e9es/renamed")
         (client/rmdir! connection "/donn\u00e9es")
         (is (= [] (client/read-dir connection "/")))
         ;; Leave an open file for the server to close on disconnect.
         (client/create connection "/abandoned"))))))

(deftest directory-pages-flags-errors-and-no-overwrite
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (support/session!
       fs
       (fn [connection]
         (doseq [n (range 70)]
           (with-open [file (client/create connection (str "/file-" n))]
             (client/write! file (byte-array [(byte n)]))))
         (is (= 70 (count (client/read-dir connection "/"))))
         (is (= 4 (support/remote-code #(client/rename! connection "/file-0" "/file-1"))))
         (with-open [file (client/open connection "/file-1")]
           (is (= [1] (vec (client/read! file 1)))))
         (is (= 4 (support/remote-code #(client/open-file connection "/file-0" 42))))
         (is (= 5 (support/remote-code #(client/open-file connection "/file-0" 0))))
         (is (= 5 (support/remote-code #(client/open-file connection "/file-0" 65))))
         (is (= 8 (support/remote-code #(client/mkdir! connection "/unsupported" {:size 0}))))
         (is (= 2 (support/remote-code #(client/mkdir! connection "/missing/child"))))
         (with-open [file (client/open-file connection "/file-2" 3)]
           (is (= 1 (client/write-at! file 0 (byte-array [-128]))))
           (is (= [-128] (vec (client/read-at! file 0 1))))
           (is (thrown? IllegalArgumentException (client/read-at! file 0 0)))
           (is (thrown? IllegalArgumentException (client/write! file (byte-array 32769)))))
         (let [file (client/open connection "/file-0")]
           (.close ^Closeable file)
           (.close ^Closeable file)
           (is (thrown? IOException (client/read! file 1)))))))))

(deftest strict-v3-request-and-name-encoding
  (support/with-directory [root]
    (Files/write (.resolve root "a") (byte-array [-1]) (make-array java.nio.file.OpenOption 0))
    (with-open [fs (backend/filesystem root)]
      (let [packets (support/raw-session!
                     fs [[:open 1 #(do (wire/write-string! % "/a") (wire/write-u32! % 1)
                                       (wire/write-attrs! % {}))]
                         [:read 2 #(do (wire/write-string! % "h1") (wire/write-u64! % 0)
                                       (wire/write-u32! % 4294967295))]
                         [:readdir 3 #(wire/write-string! % "h1")]
                         [:open 4 #(do (wire/write-string! % "/must-not-create")
                                       (wire/write-u32! % 26))]
                         [:stat 5 #(do (wire/write-string! % "/a") (wire/write-u32! % 0))]
                         [99 6 (fn [_])]
                         [:opendir 7 #(wire/write-string! % "/")]
                         [:readdir 8 #(wire/write-string! % "h2")]
                         [:readlink 9 #(wire/write-string! % "/a")]])
            replies (rest packets)]
        (is (= [102 101 101 101 101 101 102 104 101] (mapv :type replies)))
        (is (= [5 4 5 5 8] (mapv support/status-code (take 5 (rest replies)))))
        (is (= 8 (support/status-code (last replies))))
        (is (not (Files/exists (.resolve root "must-not-create") (make-array java.nio.file.LinkOption 0))))
        (let [in (wire/reader (:payload (nth replies 7)))]
          (is (= 8 (wire/read-u32 in)))
          (is (= 1 (wire/read-u32 in)))
          (is (= "a" (wire/read-string in)))
          (is (= "a" (wire/read-string in)))
          (is (= 1 (:size (wire/read-attrs in))))
          (wire/finish! in))))))

(deftest handle-limit-rejects-before-truncating
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (support/session!
       fs
       (fn [connection]
         (let [files (vec (repeatedly server/max-handles #(client/open-file connection "/held" 10)))]
           (client/write! (first files) (byte-array [42]))
           (is (= 4 (support/remote-code #(client/create connection "/held"))))
           (is (= 1 (:size (client/stat connection "/held"))))
           (.close ^Closeable (first files))
           (with-open [replacement (client/open connection "/held")]
             (is (= [42] (vec (client/read! replacement 1)))))))))))

(deftest concurrent-callers-share-a-session
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (support/session!
       fs
       (fn [connection]
         (let [requests (doall (repeatedly 8 #(future (client/stat connection "/"))))]
           (doseq [request requests]
             (is (map? (deref request 5000 ::timeout))))))))))
