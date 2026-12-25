(ns clojure-libs.protocols.irc.sasl
  (:refer-clojure :exclude [bytes])
  (:require [clojure.string :as str]
            [clojure-libs.protocols.irc.message :as message])
  (:import [com.ongres.scram.client ScramClient ScramClient$ChannelBinding ScramSession]
           [com.ongres.scram.common ScramMechanism ScramMechanisms]
           [com.ongres.scram.common.stringprep StringPreparations]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util Base64]
           [javax.crypto Mac SecretKeyFactory]
           [javax.crypto.spec PBEKeySpec SecretKeySpec]
           [org.mindrot.jbcrypt BCrypt]))

(defn encode [^bytes data] (.encodeToString (Base64/getEncoder) data))
(defn decode [^String data] (.decode (Base64/getDecoder) data))
(defn bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn password-hash
  ([password] (password-hash password 12))
  ([password cost]
   (when-not (and (string? password) (<= 1 (message/utf8-size password) 72) (<= 4 cost 14))
     (throw (ex-info "Invalid bcrypt password or cost" {})))
   (BCrypt/hashpw password (BCrypt/gensalt (int cost)))))

(defn valid-hash? [hash]
  (boolean (and (string? hash) (re-matches #"\$2a\$(?:0[4-9]|1[0-4])\$[./A-Za-z0-9]{53}" hash))))

(defn password-matches? [password hash]
  (and (string? password) (<= (message/utf8-size password) 72) (valid-hash? hash)
       (BCrypt/checkpw password hash)))

(def mechanisms #{"PLAIN" "EXTERNAL" "SCRAM-SHA-256" "SCRAM-SHA-512"})

;; Ongres 2.1 has a mechanism SPI but no SHA-512 entry, so use the JDK primitives.
(def ^:private sha512
  (reify ScramMechanism
    (getName [_] "SCRAM-SHA-512")
    (supportsChannelBinding [_] false)
    (algorithmKeyLength [_] 512)
    (digest [_ data] (.digest (MessageDigest/getInstance "SHA-512") ^bytes data))
    (hmac [_ key data]
      (let [mac (doto (Mac/getInstance "HmacSHA512") (.init (SecretKeySpec. ^bytes key "HmacSHA512")))]
        (.doFinal mac ^bytes data)))
    (saltedPassword [_ preparation password salt iterations]
      (let [spec (PBEKeySpec. (.toCharArray ^String (.normalize preparation password)) salt iterations 512)]
        (try (.getEncoded (.generateSecret (SecretKeyFactory/getInstance "PBKDF2WithHmacSHA512") spec))
             (finally (.clearPassword spec)))))))

(defn mechanism
  "Creates fresh per-connection state. SCRAM uses the established Ongres implementation."
  [{:keys [mechanism username password authzid] :or {mechanism "PLAIN" authzid ""}}]
  (let [name (message/upper-case mechanism)]
    (when-not (mechanisms name) (throw (ex-info "Unsupported SASL mechanism" {:mechanism name})))
    (doseq [s (if (= name "EXTERNAL") [authzid] [username password authzid])]
      (when-not (and (string? s) (not (re-find #"[\x00\r\n]" s)) (<= (message/utf8-size s) 4096))
        (throw (ex-info "Invalid SASL credentials" {}))))
    (when (and (str/starts-with? name "SCRAM") (seq authzid))
      (throw (ex-info "SCRAM authzid is not supported" {})))
    (let [session (when (str/starts-with? name "SCRAM")
                    (-> (ScramClient/channelBinding ScramClient$ChannelBinding/NO)
                        (.stringPreparation StringPreparations/SASL_PREPARATION)
                        (.selectClientMechanism (if (= name "SCRAM-SHA-512") sha512 ScramMechanisms/SCRAM_SHA_256))
                        (.setup)
                        (.scramSession username)))]
      {:name name :username username :password password :authzid authzid
       :session session :state (atom {:phase :initial :complete? false})})))

(defn next!
  "Returns response bytes. A SCRAM session is complete only after server signature verification."
  [{:keys [name username password authzid session state]} challenge]
  (let [{:keys [phase processor]} @state]
    (when (> (alength ^bytes challenge) 8192) (throw (ex-info "SASL challenge too large" {})))
    (cond
      (and (= phase :initial) (#{"PLAIN" "EXTERNAL"} name))
      (do (reset! state {:phase :done :complete? true})
          (bytes (if (= name "PLAIN") (str authzid "\u0000" username "\u0000" password) authzid)))

      (= phase :initial)
      (do (reset! state {:phase :server-first :complete? false})
          (bytes (.clientFirstMessage ^ScramSession session)))

      (= phase :server-first)
      (let [first (.receiveServerFirstMessage ^ScramSession session (String. ^bytes challenge StandardCharsets/UTF_8))]
        (when-not (<= 4096 (.getIteration first) 1000000)
          (throw (ex-info "SCRAM iteration count outside policy" {})))
        (let [final (.clientFinalProcessor first ^String password)]
          (reset! state {:phase :server-final :processor final :complete? false})
          (bytes (.clientFinalMessage final))))

      (= phase :server-final)
      (do (.receiveServerFinalMessage processor (String. ^bytes challenge StandardCharsets/UTF_8))
          (reset! state {:phase :done :complete? true})
          (byte-array 0))

      :else (throw (ex-info "Unexpected SASL challenge" {})))))

(defn chunks [^bytes response]
  (let [encoded (encode response) size (count encoded)]
    (cond-> (mapv #(subs encoded % (min size (+ % 400))) (range 0 size 400))
      (zero? (mod size 400)) (conj "+"))))
