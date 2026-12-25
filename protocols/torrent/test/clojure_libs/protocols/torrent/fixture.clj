(ns clojure-libs.protocols.torrent.fixture
  (:require [clojure-libs.protocols.torrent.bencode :as b]
            [clojure-libs.protocols.torrent.bitfield :as bitfield]
            [clojure-libs.protocols.torrent.cli :as cli]
            [clojure-libs.protocols.torrent.metainfo :as metainfo]
            [clojure-libs.protocols.torrent.output :as output]
            [clojure-libs.protocols.torrent.peer :as peer]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io EOFException File]
           [java.net InetSocketAddress ServerSocket Socket SocketException SocketTimeoutException]
           [java.nio.file Files OpenOption Paths]
           [java.util Arrays]
           [java.util.concurrent Executors TimeUnit]))

(defn hashes ^bytes [^bytes data piece-length]
  (byte-array (mapcat #(seq (metainfo/sha1 (Arrays/copyOfRange data (int %) (int (min (alength data) (+ % piece-length))))))
                      (range 0 (alength data) piece-length))))

(defn torrent-bytes [data announce options]
  (b/encode
   {"announce" announce
    "info" (cond-> {"name" (or (:name options) "payload.bin")
                    "piece length" (or (:piece-length options) 32768)
                    "pieces" (hashes data (or (:piece-length options) 32768))}
             (:files options) (assoc "files" (mapv (fn [{:keys [length path]}] {"length" length "path" path}) (:files options)))
             (not (:files options)) (assoc "length" (alength ^bytes data)))}))

(defn- serve-peer! [^Socket socket meta ^bytes data options requests]
  (.setSoTimeout socket 5000)
  (peer/handshake socket (if (:wrong-info-hash? options) (byte-array 20) (:info-hash meta)) (b/bytes "-FIXTURE-00000000000"))
  (let [input (.getInputStream socket) output (.getOutputStream socket)
        interested (peer/read-message input)
        bits (bitfield/create (count (:pieces (:info meta))))]
    (when-not (= :interested (:id interested)) (b/fail "Fixture expected interested"))
    (doseq [i (range (count (:pieces (:info meta))))
            :when (or (nil? (:available options)) (contains? (:available options) i))]
      (bitfield/set! bits i))
    (peer/write-message output nil)
    (peer/write-message output {:id :bitfield :payload bits})
    (peer/write-message output {:id :choke})
    (peer/write-message output {:id :unchoke})
    (loop []
      (let [message (peer/read-message input)]
        (when-not (= :request (:id message)) (b/fail "Fixture expected request"))
        (let [{:keys [index begin length] :as request} (peer/parse-request (:payload message))
              offset (+ (* index (:piece-length (:info meta))) begin)
              end (+ offset length)]
          (when-not (and (< index (count (:pieces (:info meta))))
                         (<= end (alength data))
                         (<= (+ begin length) (:piece-length (:info meta))))
            (b/fail "Fixture received out-of-bounds request"))
          (swap! requests conj request)
          (when-let [on-request (:on-request options)] (on-request request))
          (let [block (Arrays/copyOfRange data (int offset) (int end))]
            (when (:corrupt? options) (aset-byte block 0 (unchecked-byte (bit-xor 1 (aget block 0)))))
            (peer/write-message output {:id :piece :payload (peer/format-piece index begin block)}))
          (recur))))))

(defn start!
  "Start an in-memory HTTP tracker and TCP peer, both bound only to loopback."
  ([data] (start! data {}))
  ([data options]
   (let [data (b/bytes data)
         executor (Executors/newCachedThreadPool)
         listener (doto (ServerSocket.) (.bind (InetSocketAddress. "127.0.0.1" 0)) (.setSoTimeout 200))
         server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
         url (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/announce")
         encoded (torrent-bytes data url options)
         meta (metainfo/decode encoded)
         closed? (atom false) sockets (atom #{}) errors (atom []) queries (atom []) requests (atom [])
         port (.getLocalPort listener)
         compact (byte-array (map unchecked-byte [127 0 0 1 (bit-shift-right port 8) (bit-and port 255)]))]
     (.setExecutor server executor)
     (.createContext server "/announce"
                     (reify HttpHandler
                       (handle [_ exchange]
                         (try
                           (let [query (.getRawQuery (.getRequestURI exchange))
                                 _ (swap! queries conj query)
                                 _ (when-let [on-announce (:on-announce options)] (on-announce query))
                                 body (or (:tracker-body options)
                                          (b/encode {"interval" 60 "peers"
                                                     (cond (:no-peers? options) (byte-array 0)
                                                           (:list-peers? options) [{"ip" "127.0.0.1" "port" port}]
                                                           :else compact)}))]
                             (.sendResponseHeaders exchange (or (:tracker-status options) 200) (alength ^bytes body))
                             (with-open [out (.getResponseBody exchange)] (.write out ^bytes body)))
                           (catch Exception e (swap! errors conj e))
                           (finally (.close exchange))))))
     (.start server)
     (.submit executor
              ^Runnable
              (fn []
                (while (not @closed?)
                  (try
                    (let [socket (.accept listener)]
                      (swap! sockets conj socket)
                      (.submit executor ^Runnable
                               (fn []
                                 (try (with-open [socket socket]
                                        (if-let [handler (:peer-handler options)]
                                          (handler socket meta data)
                                          (serve-peer! socket meta data options requests)))
                                      (catch EOFException _ nil)
                                      (catch SocketException _ nil)
                                      (catch Exception e (swap! errors conj e))
                                      (finally (swap! sockets disj socket))))))
                    (catch SocketTimeoutException _ nil)
                    (catch SocketException e (when-not @closed? (swap! errors conj e)))))))
     {:meta meta :torrent-bytes encoded :data data :url url :port port
      :queries queries :requests requests :errors errors
      :close! (fn []
                (reset! closed? true)
                (.close listener)
                (.stop server 0)
                (doseq [socket @sockets] (.close ^Socket socket))
                (.shutdownNow executor)
                (.awaitTermination executor 5 TimeUnit/SECONDS))})))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-fixture [[binding [data options]] & body]
  `(let [~binding (start! ~data ~options)]
     (try ~@body (finally ((:close! ~binding))))))

(defn start-process! [& args]
  (let [source (io/file (.toURI (io/resource "clojure_libs/protocols/torrent/fixture.clj")))
        directory (nth (iterate #(.getParentFile ^File %) source) 5)
        command (into ["clojure"] args)]
    (.start (doto (ProcessBuilder. ^java.util.List command)
              (.directory directory) (.redirectErrorStream true)))))

(defn start-cli! [& args]
  (apply start-process! "-M:cli" args))

(defn cli! [& args]
  (let [process (apply start-cli! args)]
    (when-not (.waitFor process 30 TimeUnit/SECONDS)
      (.destroyForcibly process)
      (b/fail "Fixture CLI timed out"))
    {:command (into ["clojure" "-M:cli"] args)
     :status (.exitValue process) :output (slurp (.getInputStream process))}))

(defn demo!
  "Exercise the real CLI against a fresh loopback tracker and peer for each mode."
  [directory]
  (let [directory (.toAbsolutePath (Paths/get (str directory) (make-array String 0)))
        data (b/bytes (apply str (repeat 4000 "loopback torrent data\n")))]
    (when-not (Files/isDirectory directory (make-array java.nio.file.LinkOption 0))
      (b/fail "Demo directory must already exist"))
    (doseq [[name options] [["single" {}]
                            ["multi" {:name "bundle" :files [{:path ["one.txt"] :length 13}
                                                             {:path ["empty"] :length 0}
                                                             {:path ["sub" "two.txt"] :length (- (alength data) 13)}]}]]]
      (with-fixture [fixture [data options]]
        (let [torrent (.resolve directory (str name ".torrent"))
              destination (.resolve directory name)]
          (Files/write torrent ^bytes (:torrent-bytes fixture)
                       (into-array OpenOption [java.nio.file.StandardOpenOption/CREATE_NEW java.nio.file.StandardOpenOption/WRITE]))
          (doseq [args [["info" (str torrent)] ["download" "-o" (str destination) (str torrent)]]]
            (let [{:keys [command status output]} (apply cli! args)]
              (println "$" (str/join " " command))
              (print output)
              (when-not (zero? status) (b/fail "Demo CLI command failed"))))
          (when (seq @(:errors fixture)) (throw (first @(:errors fixture)))))))))

(defn- pause-staging! [torrent destination ready]
  (let [store-var (ns-resolve 'clojure-libs.protocols.torrent.output 'create-store)
        original @store-var]
    (with-redefs-fn
      {store-var (fn [& args]
                   (let [store (apply original args)]
                     (Files/createFile (output/path ready) (make-array java.nio.file.attribute.FileAttribute 0))
                     (Thread/sleep 60000)
                     store))}
      #(cli/run ["download" "-o" destination torrent]))))

(defn -main [& args]
  (if (= "--pause-staging" (first args))
    (apply pause-staging! (rest args))
    (do (when-not (= 1 (count args)) (b/fail "usage: clojure -M:demo <existing-empty-directory>"))
        (demo! (first args)))))
