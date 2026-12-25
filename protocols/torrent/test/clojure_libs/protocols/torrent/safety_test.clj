(ns ^{:clj-kondo/config '{:lint-as {clojure-libs.protocols.torrent.fixture/with-fixture clojure.core/let
                                    clojure-libs.protocols.torrent.download-test/with-directory clojure.core/let}}}
 clojure-libs.protocols.torrent.safety-test
  (:require [clojure-libs.protocols.torrent.download :as download]
            [clojure-libs.protocols.torrent.download-test :as support]
            [clojure-libs.protocols.torrent.fixture :as fixture]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.output :as output]
            [clojure-libs.protocols.torrent.peer :as peer]
            [clojure-libs.protocols.torrent.tracker :as tracker]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util Arrays]))

(def empty-meta (metainfo/decode (fixture/torrent-bytes (byte-array 0) "" {})))

(deftest preserves-existing-output-and-part-files
  (support/with-directory [directory (support/temporary-directory)]
    (let [destination (.resolve directory "output") temporary (.resolve directory "output.part")]
      (support/write! destination "keep destination")
      (is (thrown? Exception (output/download! empty-meta destination)))
      (is (= "keep destination" (slurp (str destination))))
      (Files/delete destination)
      (support/write! temporary "keep partial")
      (is (thrown? Exception (output/download! empty-meta destination)))
      (is (= "keep partial" (slurp (str temporary))))
      (is (not (support/exists? destination))))))

(deftest rejects-existing-symlinks-and-parent-symlinks
  (support/with-directory [directory (support/temporary-directory)]
    (let [outside (.resolve directory "outside")
          link (.resolve directory "link")
          temporary (.resolve directory "download.part")]
      (Files/createDirectory outside (make-array FileAttribute 0))
      (support/write! (.resolve outside "untouched") "keep")
      (Files/createSymbolicLink link outside (make-array FileAttribute 0))
      (is (thrown? Exception (output/download! empty-meta (.resolve link "escape"))))
      (is (thrown? Exception (output/download! empty-meta link)))
      (Files/createSymbolicLink temporary (.resolve outside "untouched") (make-array FileAttribute 0))
      (is (thrown? Exception (output/download! empty-meta (.resolve directory "download"))))
      (is (Files/isSymbolicLink temporary))
      (is (= "keep" (slurp (str (.resolve outside "untouched")))))
      (is (not (support/exists? (.resolve outside "escape")))))))

(deftest refuses-output-created-during-download
  (support/with-directory [directory (support/temporary-directory)]
    (let [destination (.resolve directory "output")]
      (fixture/with-fixture [service ["payload"
                                      {:on-announce (fn [query]
                                                      (when (str/includes? query "event=completed")
                                                        (support/write! destination "other writer")))}]]
        (is (thrown-with-msg? Exception #"already exists"
                              (output/download! (:meta service) destination {:timeout-ms 1000})))
        (is (= "other writer" (slurp (str destination))))
        (is (not (support/exists? (.resolve directory "output.part"))))))))

(deftest injected-staging-symlink-cannot-escape
  (support/with-directory [directory (support/temporary-directory)]
    (let [outside (.resolve directory "outside")
          stage (.resolve directory "output.part")
          swapped? (atom false)]
      (Files/createDirectory outside (make-array FileAttribute 0))
      (support/write! (.resolve outside "payload") "untouched")
      (fixture/with-fixture
        [service ["verified"
                  {:files [{:path ["sub" "payload"] :length 8}]
                   :on-request (fn [_]
                                 (when (compare-and-set! swapped? false true)
                                   (Files/delete (.resolve stage "sub/payload"))
                                   (Files/delete (.resolve stage "sub"))
                                   (Files/createSymbolicLink (.resolve stage "sub") outside (make-array FileAttribute 0))))}]]
        (is (thrown? Exception (output/download! (:meta service) (.resolve directory "output") {:timeout-ms 1000})))
        (is (= "untouched" (slurp (str (.resolve outside "payload")))))
        (is (not (support/exists? stage)))
        (is (not (support/exists? (.resolve directory "output"))))))))

(deftest tracker-and-peer-failover
  (fixture/with-fixture [first-peer [(support/payload) {:available #{0}}]]
    (fixture/with-fixture [second-peer [(support/payload) {:available #{1 2} :list-peers? true}]]
      (let [meta (assoc (:meta first-peer) :announce-list [[(:url second-peer)]])
            bytes (byte-array 90001)]
        (download/download! meta (fn [^bytes data offset] (System/arraycopy data 0 bytes offset (alength data)))
                            {:timeout-ms 1000})
        (is (Arrays/equals bytes (:data first-peer)))
        (is (= #{0} (set (map :index @(:requests first-peer)))))
        (is (= #{1 2} (set (map :index @(:requests second-peer))))))))
  (fixture/with-fixture [bad-tracker ["retry" {:tracker-status 503}]]
    (fixture/with-fixture [good-tracker ["retry" {}]]
      (let [meta (assoc (:meta good-tracker) :announce (:url bad-tracker)
                        :announce-list [[(:url good-tracker)]])
            bytes (byte-array 5)]
        (is (= 5 (:bytes (download/download! meta
                                             (fn [^bytes data offset] (System/arraycopy data 0 bytes offset (alength data)))
                                             {:timeout-ms 1000}))))
        (is (= "retry" (String. bytes "UTF-8")))))))

(deftest malformed-peer-state-is-rejected
  (doseq [kind [:bad-bitfield :late-bitfield :bad-have :wrong-hash]]
    (fixture/with-fixture
      [service ["payload"
                {:peer-handler
                 (fn [socket meta _]
                   (peer/handshake socket (if (= kind :wrong-hash) (byte-array 20) (:info-hash meta)) (byte-array 20))
                   (let [out (.getOutputStream ^java.net.Socket socket)]
                     (peer/read-message (.getInputStream ^java.net.Socket socket))
                     (case kind
                       :bad-bitfield (peer/write-message out {:id :bitfield :payload (byte-array [1])})
                       :late-bitfield (do (peer/write-message out {:id :have :payload (peer/format-have 0)})
                                          (peer/write-message out {:id :bitfield :payload (byte-array [(unchecked-byte 128)])}))
                       :bad-have (peer/write-message out {:id :have :payload (peer/format-have 1)})
                       nil)))}]]
      (is (thrown? Exception (download/download! (:meta service) (fn [_ _]) {:timeout-ms 300}))))))

(deftest handshake-checks-tracker-peer-id
  (fixture/with-fixture [service ["payload" {}]]
    (with-redefs [tracker/announce (fn [& _]
                                     {:peers [{:host "127.0.0.1" :port (:port service) :peer-id (byte-array 20)}]})]
      (is (thrown-with-msg? Exception #"Peer ID does not match"
                            (download/download! (:meta service) (fn [_ _] (throw (ex-info "Unexpected write" {})))
                                                {:timeout-ms 1000}))))))

(deftest cleanup-before-staging-never-creates-or-deletes-unowned-paths
  (support/with-directory [directory (support/temporary-directory)]
    (let [staging (ns-resolve 'clojure-libs.protocols.torrent.output 'staging)
          cleanup! (ns-resolve 'clojure-libs.protocols.torrent.output 'cleanup!)
          create-store (ns-resolve 'clojure-libs.protocols.torrent.output 'create-store)
          temporary (.resolve directory "output.part")
          context (staging temporary true)]
      (cleanup! context)
      (is (thrown-with-msg? Exception #"cancelled during staging"
                            (create-store {:info {:files [{:path ["one"] :length 0}]}} temporary context)))
      (is (not (support/exists? temporary)))
      (support/write! temporary "not owned")
      (cleanup! (staging temporary false))
      (is (= "not owned" (slurp (str temporary)))))))

(deftest cleanup-during-staging-prevents-further-creation
  (support/with-directory [directory (support/temporary-directory)]
    (let [staging (ns-resolve 'clojure-libs.protocols.torrent.output 'staging)
          cleanup! (ns-resolve 'clojure-libs.protocols.torrent.output 'cleanup!)
          create-store (ns-resolve 'clojure-libs.protocols.torrent.output 'create-store)
          temporary (.resolve directory "output.part")
          context (staging temporary true)
          paused (promise) resume (promise)
          entries (lazy-seq (cons {:path ["one"] :length 0}
                                  (lazy-seq (deliver paused true) @resume [{:path ["two"] :length 0}])))
          worker (future (try (create-store {:info {:files entries}} temporary context)
                              (catch Exception e e)))]
      (try
        (is (deref paused 2000 false))
        (is (support/exists? (.resolve temporary "one")))
        (cleanup! context)
        (is (not (support/exists? temporary)))
        (deliver resume true)
        (let [result (deref worker 2000 nil)]
          (is (instance? Exception result))
          (is (and (instance? Exception result)
                   (str/includes? (.getMessage ^Exception result) "cancelled during staging"))))
        (is (not (support/exists? temporary)))
        (finally (deliver resume true) (cleanup! context))))))
