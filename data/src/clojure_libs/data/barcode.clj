(ns clojure-libs.data.barcode
  (:import [com.google.zxing BarcodeFormat BinaryBitmap DecodeHintType MultiFormatReader MultiFormatWriter NotFoundException]
           [com.google.zxing.client.j2se BufferedImageLuminanceSource MatrixToImageWriter]
           [com.google.zxing.common HybridBinarizer]
           [java.awt.image BufferedImage]))

(def formats
  {:aztec BarcodeFormat/AZTEC :codabar BarcodeFormat/CODABAR
   :code39 BarcodeFormat/CODE_39 :code93 BarcodeFormat/CODE_93 :code128 BarcodeFormat/CODE_128
   :data-matrix BarcodeFormat/DATA_MATRIX :ean8 BarcodeFormat/EAN_8 :ean13 BarcodeFormat/EAN_13
   :itf BarcodeFormat/ITF :qr-code BarcodeFormat/QR_CODE :rss14 BarcodeFormat/RSS_14
   :upca BarcodeFormat/UPC_A})

(defn dimension "Return 1 or 2 for supported barcode formats, otherwise 0." [format]
  (cond
    (#{:aztec :data-matrix :qr-code} format) 2
    (contains? formats format) 1
    :else 0))

(defn- validate-dimensions! [width height]
  (when-not (and (integer? width) (integer? height) (pos? width) (pos? height)
                 (<= width 16384) (<= height 16384) (<= (* width height) 16777216))
    (throw (ex-info "Barcode dimensions must be positive, at most 16384 per side and 16 Mi pixels" {}))))

(defn- encode-matrix [contents format width height]
  (.encode (MultiFormatWriter.) contents (get formats format) (int width) (int height)))

(defn encode "Encode contents as a BufferedImage, using a keyword from formats." [contents format width height]
  (validate-dimensions! width height)
  (when-not (and (contains? formats format) (not (#{:aztec :rss14} format)))
    (throw (ex-info "Unsupported barcode encoding format" {:type ::unsupported-format :format format})))
  (when-not (and (string? contents) (<= (count contents) 16384))
    (throw (ex-info "Barcode contents must be a string of at most 16384 characters" {})))
  (let [intrinsic (encode-matrix contents format 0 0)
        min-width (.getWidth intrinsic)
        min-height (.getHeight intrinsic)]
    (validate-dimensions! min-width min-height)
    (validate-dimensions! (max width min-width) (max height min-height))
    (let [matrix (if (and (<= width min-width) (<= height min-height))
                   intrinsic
                   (encode-matrix contents format width height))]
      (validate-dimensions! (.getWidth matrix) (.getHeight matrix))
      (MatrixToImageWriter/toBufferedImage matrix))))

(defn decode "Decode the first barcode. Returns {:text :bytes :format}." [^BufferedImage image]
  (when-not image (throw (ex-info "Barcode not found" {:type ::not-found})))
  (let [bitmap (BinaryBitmap. (HybridBinarizer. (BufferedImageLuminanceSource. image)))
        hints {DecodeHintType/TRY_HARDER true
               DecodeHintType/RETURN_CODABAR_START_END true
               DecodeHintType/POSSIBLE_FORMATS (vec (vals formats))}
        read-code (fn [options]
                    (try (.decode (MultiFormatReader.) bitmap options)
                         (catch NotFoundException _ nil)))
        result (or (read-code hints) (read-code (assoc hints DecodeHintType/PURE_BARCODE true)))]
    (when-not result (throw (ex-info "Barcode not found" {:type ::not-found})))
    {:text (.getText result)
     :bytes (when-let [bytes (.getRawBytes result)] (aclone bytes))
     :format (get (into {} (map (fn [[k v]] [v k])) formats) (.getBarcodeFormat result))}))
