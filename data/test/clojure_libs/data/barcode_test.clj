(ns clojure-libs.data.barcode-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure-libs.data.barcode :as barcode])
  (:import [com.google.zxing.common BitMatrix]
           [java.awt.image BufferedImage]
           [java.io ByteArrayInputStream ByteArrayOutputStream]
           [javax.imageio ImageIO]))

(deftest barcode-image-roundtrips
  (doseq [[format input expected width height]
          [[:codabar "A1234B" "A1234B" 320 100]
           [:code39 "HELLO-39" "HELLO-39" 320 100]
           [:code93 "HELLO93" "HELLO93" 320 100]
           [:code128 "HELLO-1D" "HELLO-1D" 320 100]
           [:data-matrix "hello matrix" "hello matrix" 160 160]
           [:ean8 "1234567" "12345670" 320 100]
           [:ean13 "123456789012" "1234567890128" 320 100]
           [:itf "123456" "123456" 320 100]
           [:qr-code "hello 2d" "hello 2d" 160 160]
           [:upca "12345678901" "123456789012" 320 100]]]
    (testing (name format)
      (let [image (barcode/encode input format width height)
            output (ByteArrayOutputStream.)]
        (is (instance? BufferedImage image))
        (is (ImageIO/write image "png" output))
        (let [decoded (barcode/decode (ImageIO/read (ByteArrayInputStream. (.toByteArray output))))]
          (is (= expected (:text decoded)))
          (is (= format (:format decoded)))
          (is (or (nil? (:bytes decoded)) (bytes? (:bytes decoded)))))))))

(deftest format-dimensions-and-errors
  (doseq [format [:aztec :qr-code :data-matrix]] (is (= 2 (barcode/dimension format))))
  (doseq [format [:codabar :code39 :code93 :code128 :ean8 :ean13 :itf :rss14 :upca]]
    (is (= 1 (barcode/dimension format))))
  (is (zero? (barcode/dimension :unknown)))
  (doseq [format [:unknown :aztec :rss14]]
    (is (= ::barcode/unsupported-format
           (try (barcode/encode "x" format 100 100) (catch Exception e (:type (ex-data e)))))))
  (doseq [[width height] [[0 1] [1 -1] [1.5 2] [16385 1] [5000 5000]]]
    (is (thrown? Exception (barcode/encode "x" :qr-code width height))))
  (doseq [image [nil (BufferedImage. 32 32 BufferedImage/TYPE_BYTE_GRAY)]]
    (is (= ::barcode/not-found
           (try (barcode/decode image) (catch Exception e (:type (ex-data e)))))))
  (is (thrown? Exception (barcode/encode "letters" :ean8 100 100))))

(deftest intrinsic-dimensions-are-checked-before-scaling
  (let [encode-matrix #'clojure-libs.data.barcode/encode-matrix
        original @encode-matrix]
    (doseq [[contents width height] [[(apply str (repeat 1500 "a")) 1 1]
                                     [(apply str (repeat 200 "a")) 1 16384]]]
      (let [calls (atom [])]
        (with-redefs-fn {encode-matrix
                         (fn [text format w h]
                           (swap! calls conj [w h])
                           (original text format w h))}
          #(is (thrown-with-msg? Exception #"dimensions" (barcode/encode contents :code128 width height))))
        (is (= [[0 0]] @calls))))))

(deftest actual-matrix-dimensions-are-checked-before-image-allocation
  (let [calls (atom [])]
    (with-redefs-fn {#'clojure-libs.data.barcode/encode-matrix
                     (fn [_ _ width height]
                       (swap! calls conj [width height])
                       (if (zero? width) (BitMatrix. 21 21) (BitMatrix. 16385 1)))}
      #(is (thrown-with-msg? Exception #"dimensions" (barcode/encode "x" :qr-code 100 100))))
    (is (= [[0 0] [100 100]] @calls)))
  (with-redefs-fn {#'clojure-libs.data.barcode/encode-matrix
                   (fn [& _] (throw (AssertionError. "Encoded before checking contents")))}
    #(is (thrown-with-msg? Exception #"contents" (barcode/encode (apply str (repeat 16385 "a")) :code128 1 1)))))

(deftest valid-small-requests-use-bounded-intrinsic-dimensions
  (doseq [format [:code128 :qr-code :data-matrix]]
    (let [image (barcode/encode "hello" format 1 1)]
      (is (< 1 (.getWidth image) 16385))
      (is (<= 1 (.getHeight image) 16384)))))
