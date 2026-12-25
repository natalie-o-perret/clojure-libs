(ns clojure-libs.protocols.sftp.confinement-test
  (:require [clojure.test :refer [deftest is]]
            [clojure-libs.protocols.sftp.backend :as backend]
            [clojure-libs.protocols.sftp.client :as client]
            [clojure-libs.protocols.sftp.test-support :as support])
  (:import [java.nio ByteBuffer]
           [java.nio.channels SeekableByteChannel]
           [java.nio.file Files LinkOption OpenOption StandardCopyOption]
           [java.nio.file.attribute FileAttribute]))

(def ^:private no-links (make-array LinkOption 0))

(deftest traversal-root-and-staging-are-inaccessible
  (support/with-directory [root]
    (with-open [fs (backend/filesystem root)]
      (support/session!
       fs
       (fn [connection]
         (doseq [path ["../escape" "/../escape" "/a/../../escape" "a\\..\\escape"
                       "nul\u0000name" "/.sftp-stage-forged/file"]]
           (is (= 3 (support/remote-code #(client/create connection path))) path))
         (doseq [operation [#(client/remove! connection "/")
                            #(client/rmdir! connection "/")
                            #(client/mkdir! connection "/")
                            #(client/rename! connection "/" "/moved")
                            #(client/rename! connection "/missing" "/")]]
           (is (= 3 (support/remote-code operation))))
         (is (= [] (client/read-dir connection "/")))
         (is (= 3 (support/remote-code #(client/stat connection (str "/" (.getFileName (:stage fs)))))))
         (is (= 3 (support/remote-code #(client/rename! connection
                                                        (str "/" (.getFileName (:stage fs))) "/stage")))))))
    (with-open [entries (Files/list root)]
      (is (zero? (.count entries)) "Closing the backend removes private staging"))))

(deftest symlinks-cannot-expose-or-modify-the-outside
  (support/with-directory [root]
    (support/with-directory [outside]
      (Files/write (.resolve outside "secret") (byte-array [11 -1]) (make-array OpenOption 0))
      (Files/write (.resolve root "inside") (byte-array [22]) (make-array OpenOption 0))
      (Files/createSymbolicLink (.resolve root "escape") outside (make-array FileAttribute 0))
      (Files/createSymbolicLink (.resolve root "file-link") (.resolve outside "secret") (make-array FileAttribute 0))
      (Files/createSymbolicLink (.resolve root "inside-link") (.resolve root "inside") (make-array FileAttribute 0))
      (Files/createSymbolicLink (.resolve root "dangling") (.resolve outside "new") (make-array FileAttribute 0))
      (with-open [fs (backend/filesystem root)]
        (support/session!
         fs
         (fn [connection]
           (doseq [operation [#(client/stat connection "/escape/secret")
                              #(client/open connection "/file-link")
                              #(client/stat connection "/file-link")
                              #(client/open connection "/inside-link")
                              #(client/create connection "/dangling")
                              #(client/read-dir connection "/escape")
                              #(client/mkdir! connection "/escape/new-dir")
                              #(client/remove! connection "/escape/secret")
                              #(client/rename! connection "/inside" "/escape/stolen")
                              #(client/rename! connection "/escape/secret" "/stolen")]]
             (is (= 3 (support/remote-code operation))))
           (is (= 40960 (bit-and 61440 (:permissions (client/lstat connection "/file-link")))))
           (let [entry (first (filter #(= "file-link" (:name %)) (client/read-dir connection "/")))]
             (is (= 40960 (bit-and 61440 (get-in entry [:attrs :permissions])))))
           ;; Unlinking a final symlink is safe and never removes its target.
           (client/remove! connection "/file-link"))))
      (is (= [11 -1] (vec (Files/readAllBytes (.resolve outside "secret")))))
      (is (not (Files/exists (.resolve outside "new") no-links)))
      (is (not (Files/exists (.resolve outside "new-dir") no-links)))
      (is (not (Files/exists (.resolve outside "stolen") no-links))))))

(deftest directory-symlink-swaps-stay-confined
  (support/with-directory [root]
    (support/with-directory [outside]
      (let [parent (.resolve root "parent")
            saved (.resolve root "saved")
            failure (promise)]
        (Files/createDirectory parent (make-array FileAttribute 0))
        (with-open [fs (backend/filesystem root)]
          (let [attacker (doto
                          (Thread.
                           (fn []
                             (try
                               (dotimes [_ 200]
                                 (Files/move parent saved (make-array StandardCopyOption 0))
                                 (Files/createSymbolicLink parent outside (make-array FileAttribute 0))
                                 (Thread/yield)
                                 (Files/delete parent)
                                 (Files/move saved parent (make-array StandardCopyOption 0)))
                               (deliver failure nil)
                               (catch Throwable error (deliver failure error)))))
                           (.setDaemon true)
                           (.start))]
            (dotimes [n 100]
              (try
                (let [file (backend/open-path fs "/parent/file" 26 {})]
                  (with-open [channel ^SeekableByteChannel (:channel file)]
                    (.write channel (ByteBuffer/wrap (byte-array [1])))))
                (catch java.nio.file.FileSystemException _))
              (try (backend/mkdir-path! fs (str "/parent/dir-" n) {})
                   (catch java.nio.file.FileSystemException _)))
            (.join attacker 5000)
            (is (nil? (deref failure 0 ::timeout)) (str (deref failure 0 ::timeout)))))
        (with-open [entries (Files/list outside)]
          (is (zero? (.count entries)) "Neither file writes nor mkdir follow the swapped symlink"))))))
