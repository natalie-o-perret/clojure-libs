(ns clojure-libs.protocols.ftp.ftp
  "FTP wire helpers. Invalid input throws ExceptionInfo."
  (:require [clojure.string :as str])
  (:import [java.io EOFException Reader StringReader]
           [java.net Inet6Address InetAddress]
           [java.util Locale]))

(def commands
  #{"USER" "PASS" "ACCT" "CWD" "CDUP" "SMNT" "QUIT" "REIN" "PORT" "PASV"
    "TYPE" "STRU" "MODE" "RETR" "STOR" "STOU" "APPE" "ALLO" "REST" "RNFR"
    "RNTO" "ABOR" "DELE" "RMD" "MKD" "PWD" "LIST" "NLST" "SITE" "SYST"
    "STAT" "HELP" "NOOP" "FEAT" "OPTS" "AUTH" "PBSZ" "PROT" "CCC" "SIZE"
    "MDTM" "EPSV" "EPRT" "MLSD" "MLST"})

(def reply-codes
  {:ready 220 :goodbye 221 :service-ready-tls 234 :user-ok 331
   :need-account 332 :login-ok 230 :requested-action 250 :path-created 257
   :ok 200 :command-not-implemented 502 :help 214 :file-status 213
   :data-open 150 :data-close 226 :enter-pasv 227 :enter-epsv 229
   :cannot-open-data 425 :connection-closed 426 :syntax-error 500
   :not-logged-in 530 :file-unavailable 550 :storage-exceeded 552 :bad-filename 553})

(defn clean-text
  "Validate one control-channel field without exposing it in errors."
  [value]
  (when-not (and (string? value) (not (re-find #"[\x00-\x1f\x7f]" value)))
    (throw (ex-info "FTP field contains control characters or is not text" {})))
  value)

(defn- verb [value]
  (when-not (and (string? value) (re-matches #"[A-Za-z]+" value))
    (throw (ex-info "Invalid FTP command verb" {})))
  (.toUpperCase ^String value Locale/ROOT))

(defn parse-command [line]
  (when-not (string? line) (throw (ex-info "Expected a command line" {})))
  (let [line (if (str/ends-with? line "\r\n") (subs line 0 (- (count line) 2)) line)
        [name arg] (str/split (clean-text line) #" " 2)]
    (when (> (count line) 8192) (throw (ex-info "FTP command too long" {})))
    {:name (verb name) :arg (or arg "")}))

(defn format-command
  ([command] (format-command (:name command) (or (:arg command) "")))
  ([name arg]
   (let [line (str (verb name) (when-not (empty? (clean-text arg)) (str " " arg)))]
     (when (> (count line) 8192) (throw (ex-info "FTP command too long" {})))
     (str line "\r\n"))))

(defn format-code [code]
  (when-not (and (integer? code) (<= 100 code 599))
    (throw (ex-info "Invalid FTP reply code" {:code code})))
  (str code))

(defn positive? [reply] (<= 200 (:code reply) 399))
(defn permanent? [reply] (<= 500 (:code reply) 599))
(defn new-reply [code text] (format-code code) (clean-text text) {:code code :text text})
(defn new-multiline [code & lines]
  (format-code code)
  (when (empty? lines) (throw (ex-info "A reply needs at least one line" {})))
  {:code code :lines (mapv clean-text lines) :text (last lines)})

(defn format-reply [{:keys [code text lines]}]
  (let [code (format-code code)
        lines (if (seq lines) (vec lines) [(or text "")])]
    (apply str (map-indexed (fn [i line]
                              (str code (if (= i (dec (count lines))) " " "-")
                                   (clean-text line) "\r\n")) lines))))

(defn- read-line! [^Reader reader]
  (let [out (StringBuilder.)]
    (loop []
      (let [c (.read reader)]
        (cond
          (= c -1) (throw (EOFException. "Incomplete FTP reply"))
          (= c 13) (if (= 10 (.read reader)) (str out)
                       (throw (ex-info "FTP replies require CRLF" {})))
          (or (= c 10) (= c 0)) (throw (ex-info "Invalid FTP reply line" {}))
          (>= (.length out) 8192) (throw (ex-info "FTP reply line too long" {}))
          :else (do (.append out (char c)) (recur)))))))

(defn read-reply
  "Read one bounded RFC 959 reply, including unprefixed multiline continuations."
  [^Reader reader]
  (let [first-line (read-line! reader)
        [_ digits separator text] (re-matches #"([1-5][0-9]{2})([ -])(.*)" first-line)]
    (when-not digits (throw (ex-info "Malformed FTP reply" {})))
    (let [code (Long/parseLong digits)
          text (clean-text text)]
      (if (= separator " ")
        {:code code :text text :lines [text]}
        (loop [lines [text] total (count first-line)]
          (let [line (read-line! reader)
                terminal? (str/starts-with? line (str digits " "))
                text (if (or terminal? (str/starts-with? line (str digits "-")))
                       (subs line 4) line)
                lines (conj lines (clean-text text))
                total (+ total (count line))]
            (when (or (> (count lines) 1000) (> total 1048576))
              (throw (ex-info "FTP multiline reply too long" {})))
            (if terminal? {:code code :text text :lines lines}
                (recur lines total))))))))

(defn parse-reply [wire]
  (when-not (string? wire) (throw (ex-info "Expected FTP reply text" {})))
  (with-open [reader (StringReader. wire)]
    (let [reply (read-reply reader)]
      (when-not (= -1 (.read reader)) (throw (ex-info "Trailing FTP reply data" {})))
      reply)))

(defn- port! [port]
  (when-not (and (integer? port) (<= 1 port 65535))
    (throw (ex-info "FTP port must be in 1..65535" {})))
  port)

(defn- ipv4 [host]
  (when-not (and (string? host) (re-matches #"[0-9]+(?:\.[0-9]+){3}" host))
    (throw (ex-info "Expected an IPv4 address" {})))
  (let [parts (str/split host #"\.")]
    (when-not (every? #(and (<= (count %) 3) (<= (Long/parseLong %) 255)) parts)
      (throw (ex-info "Invalid IPv4 address" {})))
    (mapv #(Long/parseLong %) parts)))

(defn format-port [host port]
  (port! port)
  (str/join "," (concat (ipv4 host) [(quot port 256) (mod port 256)])))

(defn format-eprt [protocol host port]
  (port! port)
  (case (str protocol)
    "1" (ipv4 host)
    "2" (when-not (and (string? host) (str/includes? host ":")
                       (<= (count host) 45) (re-matches #"[0-9a-fA-F:]+" host)
                       (try (instance? Inet6Address (InetAddress/getByName host))
                            (catch java.net.UnknownHostException _ false)))
          (throw (ex-info "Expected an IPv6 address" {})))
    (throw (ex-info "EPRT protocol must be 1 or 2" {})))
  (str "|" protocol "|" host "|" port "|"))

(defn- passive-text [reply code]
  (when-not (= code (:code reply)) (throw (ex-info "Unexpected passive reply code" {:reply reply})))
  (clean-text (or (last (:lines reply)) (:text reply) "")))

(defn parse-pasv-reply [reply]
  (let [text (passive-text reply 227)
        [_ body] (re-find #"\(([^()]*)\)" text)
        parts (when body (mapv str/trim (str/split body #"," -1)))]
    (when-not (and (= 6 (count parts))
                   (every? #(and (re-matches #"[0-9]{1,3}" %) (<= (Long/parseLong %) 255)) parts))
      (throw (ex-info "Malformed PASV reply" {})))
    {:host (str/join "." (take 4 parts))
     :port (port! (+ (* 256 (Long/parseLong (parts 4))) (Long/parseLong (parts 5))))}))

(defn parse-epsv-reply [reply]
  (let [text (passive-text reply 229)
        [_ body] (re-find #"\(([^()]*)\)" text)
        delimiter (when (seq body) (subs body 0 1))
        prefix (when delimiter (str delimiter delimiter delimiter))
        port (when (and body (str/starts-with? body prefix))
               (let [tail (subs body 3)]
                 (if (str/ends-with? tail delimiter) (subs tail 0 (dec (count tail))) tail)))]
    (when-not (and delimiter (<= 33 (int (first delimiter)) 126)
                   (re-matches #"[0-9]{1,5}" (or port "")))
      (throw (ex-info "Malformed EPSV reply" {})))
    (port! (Long/parseLong port))))
