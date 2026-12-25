(ns clojure-libs.data.json-stream-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure-libs.data.internal :as internal]
            [clojure-libs.data.json :as json])
  (:import [java.io ByteArrayInputStream IOException PipedInputStream PipedOutputStream
            PipedReader PipedWriter Reader StringReader]
           [java.nio.charset CharacterCodingException StandardCharsets]))

(defn- soon [task]
  (deref task 3000 ::timeout))

(defn- live-decoder [input]
  (let [pending (future (json/new-decoder input))]
    (try
      (let [decode (soon pending)]
        (assert (fn? decode) "Decoder construction must not consume live input")
        decode)
      (finally (future-cancel pending)))))

(defn- failure [decode]
  (try (decode) nil (catch Exception error error)))

(deftest construction-does-not-read
  (doseq [bytes? [false true]]
    (let [reads (atom 0)
          closed? (atom false)
          input (if bytes?
                  (proxy [ByteArrayInputStream] [(.getBytes "{}" StandardCharsets/UTF_8)]
                    (read [buffer offset length]
                      (swap! reads inc)
                      (proxy-super read buffer offset length))
                    (close [] (reset! closed? true)))
                  (proxy [StringReader] ["{}"]
                    (read [buffer offset length]
                      (swap! reads inc)
                      (proxy-super read buffer offset length))
                    (close [] (reset! closed? true))))
          decode (json/new-decoder input)]
      (is (zero? @reads))
      (is (= {} (decode)))
      (is (pos? @reads))
      (dotimes [_ 3] (is (= json/eof (decode))))
      (is (false? @closed?)))))

(deftest live-reader-returns-before-writer-closes
  (with-open [input (PipedReader.)
              output (PipedWriter. input)]
    (let [decode (live-decoder input)]
      (.write output "{\"part\":")
      (.flush output)
      (let [pending (future (decode))]
        (try
          (is (= ::waiting (deref pending 100 ::waiting)))
          (.write output "[1,2]}")
          (.flush output)
          (is (= {"part" [1 2]} (soon pending)))
          (finally (future-cancel pending))))
      (doseq [[text expected] [["[]" []] ["\"text\"" "text"] ["null " nil]
                               ["true " true] ["false " false] ["1.2300e+45 " 1.2300e+45M]
                               ["999999999999999999999999 " 999999999999999999999999N]]]
        (.write output text)
        (.flush output)
        (let [pending (future (decode))]
          (try (is (= expected (soon pending)))
               (finally (future-cancel pending)))))
      (.close output)
      (dotimes [_ 3] (is (= json/eof (decode)))))))

(deftest live-byte-stream-handles-split-utf8
  (with-open [input (PipedInputStream.)
              output (PipedOutputStream. input)]
    (let [decode (live-decoder input)
          bytes (.getBytes "{\"text\":\"caf\u00e9\"}" StandardCharsets/UTF_8)
          split 13]
      (.write output bytes 0 split)
      (.flush output)
      (let [pending (future (decode))]
        (try
          (is (= ::waiting (deref pending 100 ::waiting)))
          (.write output bytes split (- (alength bytes) split))
          (.flush output)
          (is (= {"text" "caf\u00e9"} (soon pending)))
          (finally (future-cancel pending)))))))

(deftest repeated-values-and-exact-numbers
  (let [text "{}[1,2] \"text\" null true false 999999999999999999999999 1.2300e+45 -0"
        expected [{} [1 2] "text" nil true false 999999999999999999999999N 1.2300e+45M 0]]
    (doseq [input [text (.getBytes text StandardCharsets/UTF_8)
                   (StringReader. text) (ByteArrayInputStream. (.getBytes text StandardCharsets/UTF_8))]]
      (let [decode (json/new-decoder input)]
        (doseq [value expected] (is (= value (decode))))
        (dotimes [_ 3] (is (= json/eof (decode))))))))

(deftest utf8-buffer-boundaries
  (let [value (str (.repeat "x" 4094) "\u00e9\ud83d\udca1")
        bytes (.getBytes (str "\"" value "\"") StandardCharsets/UTF_8)]
    (doseq [chunk-size [1 2 3 7 4096]]
      (let [source (proxy [ByteArrayInputStream] [bytes]
                     (read [buffer offset length]
                       (proxy-super read buffer offset (min length chunk-size))))
            decode (json/new-decoder source)]
        (is (= value (decode)))
        (is (= json/eof (decode)))))))

(deftest malformed-later-value-is-sticky
  (doseq [tail ["[1,] {}" "{\"bad\":} []" "\"unterminated" "oops {}" "[1" "{\"a\":1"]]
    (testing tail
      (let [decode (json/new-decoder (StringReader. (str "{} " tail)))]
        (is (= {} (decode)))
        (let [error (failure decode)]
          (is (instance? Exception error))
          (is (identical? error (failure decode))))))))

(deftest strict-utf8-and-io-errors
  (doseq [invalid [[0xc3 0x28] [0xc0 0xaf] [0xed 0xa0 0x80] [0xf4 0x90 0x80 0x80] [0xe2 0x82]]]
    (let [bytes (byte-array (map unchecked-byte (concat [0x22] invalid [0x22])))
          decode (json/new-decoder (ByteArrayInputStream. bytes))]
      (is (instance? CharacterCodingException (failure decode)))))
  (doseq [invalid [[0xc3 0x28] [0xc0 0xaf] [0xed 0xa0 0x80] [0xf4 0x90 0x80 0x80] [0xe2 0x82]]]
    (let [bytes (byte-array (map unchecked-byte (concat [0x7b 0x7d 0x20 0x22] invalid [0x22])))
          decode (json/new-decoder (ByteArrayInputStream. bytes))]
      (is (= {} (decode)))
      (let [error (failure decode)]
        (is (instance? CharacterCodingException error))
        (is (identical? error (failure decode))))))
  (let [source (ByteArrayInputStream. (byte-array [0x22 (unchecked-byte 0xe2) (unchecked-byte 0x82)]))]
    (is (instance? CharacterCodingException (failure (json/new-decoder source)))))
  (let [problem (IOException. "read failed")
        closed? (atom false)
        source (proxy [Reader] []
                 (read [_ _ _] (throw problem))
                 (close [] (reset! closed? true)))
        decode (json/new-decoder source)]
    (is (identical? problem (failure decode)))
    (is (identical? problem (failure decode)))
    (is (false? @closed?)))
  (let [problem (IOException. "later read failed")
        first? (atom true)
        source (proxy [Reader] []
                 (read [buffer offset _]
                   (if (compare-and-set! first? true false)
                     (do (aset-char buffer offset \{) (aset-char buffer (inc offset) \}) 2)
                     (throw problem)))
                 (close [] nil))
        decode (json/new-decoder source)]
    (is (= {} (decode)))
    (is (identical? problem (failure decode)))
    (is (identical? problem (failure decode))))
  (let [problem (IOException. "later byte read failed")
        source (proxy [ByteArrayInputStream] [(.getBytes "{}" StandardCharsets/UTF_8)]
                 (read [buffer offset length]
                   (let [n (proxy-super read buffer offset length)]
                     (if (neg? n) (throw problem) n))))
        decode (json/new-decoder source)]
    (is (= {} (decode)))
    (is (identical? problem (failure decode)))
    (is (identical? problem (failure decode)))))

(deftest malformed-input-does-not-close-caller-streams
  (doseq [bytes? [false true]]
    (let [closed? (atom false)
          source (if bytes?
                   (proxy [ByteArrayInputStream] [(.getBytes "[1," StandardCharsets/UTF_8)]
                     (close [] (reset! closed? true)))
                   (proxy [StringReader] ["[1,"] (close [] (reset! closed? true))))
          decode (json/new-decoder source)]
      (is (instance? Exception (failure decode)))
      (is (false? @closed?)))))

(deftest bounded-inputs-and-per-value-limits
  (with-redefs [internal/max-input-chars 16]
    (doseq [input ["{} {} {} {} {} {}" (.getBytes "{} {} {} {} {} {}" StandardCharsets/UTF_8)]]
      (is (instance? Exception (failure (json/new-decoder input)))))
    (doseq [input ["[0,0,0,0,0,0,0,0,0]" "                 {}" "\"123456789012345\""]
            source [(StringReader. input) (ByteArrayInputStream. (.getBytes input StandardCharsets/UTF_8))]]
      (is (thrown-with-msg? Exception #"limit" ((json/new-decoder source)))))
    (let [decode (json/new-decoder (StringReader. "\"12345678901234\"{}"))]
      (is (= "12345678901234" (decode)))
      (is (= {} (decode)))
      (is (= json/eof (decode))))
    (let [decode (json/new-decoder (StringReader. "{} {} {} {} {} {} {} {}"))]
      (dotimes [_ 8] (is (= {} (decode))))
      (is (= json/eof (decode)))))
  (doseq [text [(str (apply str (repeat 101 "[")) "0" (apply str (repeat 101 "]")))
                (apply str (repeat 1001 "1"))
                (str "{\"" (apply str (repeat 50001 "k")) "\":0}")]]
    (is (instance? Exception (failure (json/new-decoder (StringReader. text)))))))

(deftest oversized-single-value-stops-reading
  (let [reads (atom 0)
        text (str "\"" (.repeat "x" (+ internal/max-input-chars 8192)) "\"")
        source (proxy [StringReader] [text]
                 (read [buffer offset length]
                   (let [n (proxy-super read buffer offset length)]
                     (when (pos? n) (swap! reads + n))
                     n)))
        decode (json/new-decoder source)]
    (is (thrown-with-msg? Exception #"limit" (decode)))
    (is (<= @reads (+ internal/max-input-chars 4096)))
    (is (< @reads (count text)))))

(deftest many-small-values-have-no-whole-stream-limit
  (let [value (apply str (repeat 4094 "x"))
        chunk (str "\"" value "\"\n")
        n (inc (quot internal/max-input-chars (count chunk)))
        text (apply str (repeat n chunk))]
    (doseq [source [(StringReader. text) (ByteArrayInputStream. (.getBytes text StandardCharsets/UTF_8))]]
      (let [decode (json/new-decoder source)]
        (dotimes [_ n] (is (= value (decode))))
        (dotimes [_ 3] (is (= json/eof (decode))))))))
