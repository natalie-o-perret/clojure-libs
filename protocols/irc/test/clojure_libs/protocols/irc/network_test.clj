(ns clojure-libs.protocols.irc.network-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure-libs.protocols.irc.client :as client]
            [clojure-libs.protocols.irc.message :as message]
            [clojure-libs.protocols.irc.sasl :as sasl]
            [clojure-libs.protocols.irc.server :as server]
            [clojure-libs.protocols.irc.support :as support]
            [clojure-libs.protocols.irc.transport :as transport])
  (:import [java.io BufferedInputStream]
           [java.net Socket SocketException SocketTimeoutException]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [javax.crypto Mac SecretKeyFactory]
           [javax.crypto.spec PBEKeySpec SecretKeySpec]))

(defn- start-client [srv nick & [options]]
  (let [c (client/start! (merge {:port (:port srv) :nick nick :user nick} options))]
    (try (client/await-ready! c) c (catch Exception e (client/close! c) (throw e)))))

(deftest real-chat-tags-history-and-channel-privacy
  (let [srv (server/start! {:history-limit 3})
        a (start-client srv "alice") b (start-client srv "bob")
        legacy (start-client srv "old" {:disable-default-caps? true})
        outsider (start-client srv "eve")]
    (try
      (support/joined! a "#test")
      (support/joined! b "#test")
      (support/joined! legacy "#test")
      (client/send! a {:command "PRIVMSG" :params ["#test" "parent"]
                       :tags {"+reply" "reference" "account" "spoof" "msgid" "spoof" "time" "spoof"}})
      (let [received (support/take-message! b (support/text? "parent"))
            old (support/take-message! legacy (support/text? "parent"))]
        (is (= "alice" (get-in received [:prefix :nick])))
        (is (= "reference" (get-in received [:tags "+reply"])))
        (is (not= "spoof" (get-in received [:tags "msgid"])))
        (is (nil? (get-in received [:tags "account"])))
        (is (nil? (:tags old))))
      (doseq [text ["one" "two" "three"]]
        (client/send-command! a "PRIVMSG" "#test" text)
        (support/take-message! b (support/text? text)))
      (client/send-command! b "CHATHISTORY" "LATEST" "#test" "*" "2")
      (let [start (support/take-message! b (support/command? "BATCH"))
            batch (subs (message/param start 0) 1)
            replay (repeatedly 2 #(support/take-message! b (fn [m] (= batch (get-in m [:tags "batch"])))))]
        (is (= ["two" "three"] (mapv message/trailing replay)))
        (is (= (str "-" batch) (message/param (support/take-message! b (support/command? "BATCH")) 0))))
      (is (= 3 (count (get-in @(:state srv) [:channels "#test" :history]))))
      (client/send-command! outsider "CHATHISTORY" "LATEST" "#test" "*" "2")
      (is (= "#test" (message/param (support/take-message! outsider (support/command? "442")) 1)))
      (client/send! a {:command "TAGMSG" :params ["bob"] :tags {"+typing" "active" "admin" "true"}})
      (let [tag (support/take-message! b (support/command? "TAGMSG"))]
        (is (= "active" (get-in tag [:tags "+typing"])))
        (is (nil? (get-in tag [:tags "admin"]))))
      (client/send-command! outsider "OPER" "admin" "not-supported")
      (is (= "OPER" (message/param (support/take-message! outsider (support/command? "421")) 1)))
      (client/send-command! a "PRIVMSG" "bob" (apply str (repeat 490 "x")))
      (support/take-message! a (support/command? "417"))
      (client/send-command! b "PING" "recipient-survived")
      (support/take-message! b (support/command? "PONG"))
      (client/send-command! a "PING" "still-here")
      (is (= "still-here" (message/trailing (support/take-message! a (support/command? "PONG")))))
      (finally
        (doseq [c [a b legacy outsider]] (client/close! c))
        (server/stop! srv)))
    (is (empty? @(:connections srv)))
    (is (empty? (:clients @(:state srv))))))

(deftest modes-topics-invites-kicks-and-nick-collisions
  (let [srv (server/start! {}) a (start-client srv "operator") b (start-client srv "guest")
        outsider (start-client srv "outside")]
    (try
      (support/joined! a "#room")
      (support/joined! b "#room")
      (client/send-command! b "TOPIC" "#room" "not allowed")
      (support/take-message! b (support/command? "482"))
      (client/send-command! a "TOPIC" "#room" "room topic")
      (is (= "room topic" (message/trailing (support/take-message! b (support/command? "TOPIC")))))
      (client/send-command! a "MODE" "#room" "+mi")
      (support/take-message! b (support/command? "MODE"))
      (client/send-command! b "PRIVMSG" "#room" "blocked")
      (support/take-message! b (support/command? "404"))
      (client/send-command! a "MODE" "#room" "+v" "guest")
      (support/take-message! b (support/command? "MODE"))
      (client/send-command! b "PRIVMSG" "#room" "voiced")
      (support/take-message! a (support/text? "voiced"))
      (client/send-command! outsider "JOIN" "#room")
      (support/take-message! outsider (support/command? "473"))
      (client/send-command! a "INVITE" "outside" "#room")
      (support/take-message! outsider (support/command? "INVITE"))
      (support/joined! outsider "#room")
      (client/send-command! a "KICK" "#room" "outside" "bye")
      (is (= "bye" (message/trailing (support/take-message! outsider (support/command? "KICK")))))
      (client/send-command! outsider "NICK" "OPERATOR")
      (support/take-message! outsider (support/command? "433"))
      (client/send-command! b "NICK" "guest2")
      (is (= "guest2" (message/trailing (support/take-message! a (support/command? "NICK")))))
      (client/send-command! a "WHOIS" "guest2")
      (is (= "guest2" (message/param (support/take-message! a (support/command? "311")) 1)))
      (client/send-command! a "MODE" "#room" "+b" "guest2!*@*")
      (support/take-message! b (support/command? "MODE"))
      (client/send-command! b "PART" "#room" "leaving")
      (support/take-message! b (support/command? "PART"))
      (client/send-command! b "JOIN" "#room")
      (support/take-message! b (support/command? "473"))
      (client/send-command! a "MODE" "#room" "-i")
      (support/take-message! a #(and (= "MODE" (:command %)) (= "-i" (message/param % 1))))
      (client/send-command! b "JOIN" "#room")
      (support/take-message! b (support/command? "474"))
      (finally (doseq [c [a b outsider]] (client/close! c)) (server/stop! srv)))))

(deftest plaintext-opt-in-and-sasl-account-isolation
  (let [hash (sasl/password-hash "s3cr3t" 4)
        srv (server/start! {:accounts {"alice" {:password-hash hash} "bob" {:password-hash hash}}
                            :allow-insecure-auth? true :require-auth? true})]
    (try
      (is (thrown? clojure.lang.ExceptionInfo (client/start! {:port (:port srv) :password "unsafe"})))
      (is (thrown? clojure.lang.ExceptionInfo (client/start! {:port (:port srv) :sasl {:username "a" :password "b"}})))
      (let [a (start-client srv "alice" {:sasl {:username "alice" :password "s3cr3t"} :allow-insecure-auth? true})
            b (start-client srv "bob" {:sasl {:username "bob" :password "s3cr3t"} :allow-insecure-auth? true})]
        (try
          (client/send-command! a "PRIVMSG" "bob" "authenticated")
          (is (= "alice" (get-in (support/take-message! b (support/text? "authenticated")) [:tags "account"])))
          (is (= #{"alice" "bob"} (set (map :account (vals (:clients @(:state srv)))))))
          (is (every? #(not (contains? % :sasl-buffer)) (vals (:clients @(:state srv)))))
          (finally (client/close! a) (client/close! b))))
      (doseq [sasl-options [{:username "alice" :password "bad"}
                            {:username "alice" :password "s3cr3t" :authzid "bob"}
                            {:username "nobody" :password "s3cr3t"}]]
        (let [c (client/start! {:port (:port srv) :nick "failure" :sasl sasl-options :allow-insecure-auth? true})]
          (try (is (thrown? Exception (client/await-ready! c)))
               (is (not (:authenticated? @(:state c))))
               (finally (client/close! c)))))
      (let [c (client/start! {:port (:port srv) :nick "unauthenticated"})]
        (try (is (thrown? Exception (client/await-ready! c))) (finally (client/close! c))))
      (finally (server/stop! srv)))))

(deftest pending-nicknames-reserve-without-becoming-message-recipients
  (let [hash (sasl/password-hash "secret" 4)
        srv (server/start! {:accounts {"alice" {:password-hash hash}}
                            :allow-insecure-auth? true :require-auth? true})
        alice (start-client srv "alice" {:sasl {:username "alice" :password "secret"} :allow-insecure-auth? true})]
    (try
      (support/joined! alice "#private")
      (with-open [pending (Socket. "127.0.0.1" (:port srv))]
        (.setSoTimeout pending 2000)
        (.write (.getOutputStream pending) (sasl/bytes "NICK bob\r\n"))
        (is (support/eventually #(some (fn [c] (and (= "bob" (:nick c)) (false? (:registered? c))))
                                       (vals (:clients @(:state srv))))))
        (doseq [msg [(message/message "PRIVMSG" "bob" "private-message")
                     (message/message "NOTICE" "bob" "private-notice")
                     (message/message "INVITE" "bob" "#private")
                     (message/message "ISON" "bob")
                     (message/message "WHOIS" "bob")
                     (message/message "MODE" "#private" "+v" "bob")
                     (message/message "KICK" "#private" "bob" "not a member")
                     {:command "TAGMSG" :params ["bob"] :tags {"+typing" "active"}}
                     (message/message "NICK" "BOB")
                     (message/message "PING" "routing-complete")]]
          (client/send! alice msg))
        (let [replies (support/messages-through! alice #(and (= "PONG" (:command %)) (= "routing-complete" (message/trailing %))))]
          (is (= 4 (count (filter (support/command? "401") replies))))
          (is (= "" (message/trailing (first (filter (support/command? "303") replies)))))
          (is (some (support/command? "472") replies))
          (is (some (support/command? "441") replies))
          (is (some (support/command? "433") replies))
          (is (not-any? #(#{"PRIVMSG" "NOTICE" "TAGMSG"} (:command %)) replies)))
        (.write (.getOutputStream pending) (sasl/bytes "PING pending-barrier\r\n"))
        (let [input (BufferedInputStream. (.getInputStream pending))
              received (loop [messages []]
                         (let [msg (message/parse (transport/read-line! input))
                               messages (conj messages msg)]
                           (if (= "PONG" (:command msg)) messages (recur messages))))]
          (is (= ["PONG"] (mapv :command received))))
        (let [bob (first (filter #(= "bob" (:nick %)) (vals (:clients @(:state srv)))))]
          (is (false? (:registered? bob)))
          (is (nil? (:user bob)))
          (is (nil? (:account bob))))
        (is (= "alice" (:nick @(:state alice))))
        (is (empty? (get-in @(:state srv) [:channels "#private" :invited]))))
      (finally (client/close! alice) (server/stop! srv)))))

(defn- peer-ended? [^Socket socket]
  (.setSoTimeout socket 2000)
  (try (= -1 (.read (.getInputStream socket)))
       (catch SocketTimeoutException _ false)
       (catch SocketException _ true)))

(deftest malformed-peers-are-isolated-and-shutdown-unblocks-readers
  (let [srv (server/start! {:registration-timeout-ms 200}) healthy (start-client srv "healthy")]
    (try
      (doseq [wire [(sasl/bytes "PING :x\n")
                    (sasl/bytes "PING :x\rX\r\n")
                    (sasl/bytes ":spoof!u@h PRIVMSG healthy :fake\r\n")
                    (sasl/bytes (str "PING :" (apply str (repeat 253 "é")) "\r\n"))
                    (sasl/bytes (apply str (repeat 5000 "a")))
                    (byte-array [(unchecked-byte 0xc3) 40 13 10])]]
        (with-open [socket (Socket. "127.0.0.1" (:port srv))]
          (.write (.getOutputStream socket) ^bytes wire)
          (.flush (.getOutputStream socket))
          (is (peer-ended? socket))))
      (with-open [socket (Socket. "127.0.0.1" (:port srv))]
        (is (peer-ended? socket)))
      (client/send-command! healthy "PING" "healthy")
      (is (= "healthy" (message/trailing (support/take-message! healthy (support/command? "PONG")))))
      (is (= :stopped (server/stop! srv)))
      (is (= :stopped (deref (:done healthy) 2000 :timeout)))
      (finally (client/close! healthy) (server/stop! srv)))))

(defn- hmac [algorithm key data]
  (let [mac (doto (Mac/getInstance (str "Hmac" algorithm)) (.init (SecretKeySpec. ^bytes key (str "Hmac" algorithm))))]
    (.doFinal mac ^bytes data)))

(defn- scram-server-first [algorithm first]
  (let [nonce (second (re-find #",r=(.+)$" first)) salt (sasl/bytes "test-only-salt-16")
        server-first (str "r=" nonce "server,s=" (sasl/encode salt) ",i=4096")
        secret (.getEncoded (.generateSecret (SecretKeyFactory/getInstance (str "PBKDF2WithHmac" algorithm))
                                             (PBEKeySpec. (.toCharArray "pencil") salt 4096 (if (= algorithm "SHA256") 256 512))))]
    {:first first :server-first server-first :secret secret :algorithm algorithm}))

(defn- scram-server-final [{:keys [first server-first secret algorithm]} final]
  (let [[_ without-proof proof] (re-matches #"(.+),p=(.+)" final)
        auth-message (sasl/bytes (str (subs first 3) "," server-first "," without-proof))
        client-key (hmac algorithm secret (sasl/bytes "Client Key"))
        stored-key (.digest (MessageDigest/getInstance (str "SHA-" (subs algorithm 3))) client-key)
        signature (hmac algorithm stored-key auth-message)
        expected (byte-array (map #(unchecked-byte (bit-xor %1 %2)) client-key signature))]
    (when-not (MessageDigest/isEqual expected (sasl/decode proof)) (throw (ex-info "Test server rejected proof" {})))
    (str "v=" (sasl/encode (hmac algorithm (hmac algorithm secret (sasl/bytes "Server Key")) auth-message)))))

(defn- receive-auth! [peer]
  (loop [buffer ""]
    (let [msg (transport/read-message! peer) chunk (message/param msg 0)]
      (when-not (= "AUTHENTICATE" (:command msg)) (throw (ex-info "Expected AUTHENTICATE" {:message msg})))
      (let [buffer (str buffer (when-not (= "+" chunk) chunk))]
        (if (= 400 (count chunk)) (recur buffer) (String. ^bytes (sasl/decode buffer) StandardCharsets/UTF_8))))))

(defn- mock-auth-server! [options mechanism algorithm errors]
  (transport/listen!
   options
   (fn [peer]
     (try
       (dotimes [_ 3] (transport/read-message! peer))
       (transport/send! peer (message/message "CAP" "*" "LS" (str "sasl=" mechanism)))
       (let [request (transport/read-message! peer)]
         (when-not (= ["REQ" "sasl"] (:params request)) (throw (ex-info "Expected SASL REQ" {}))))
       (transport/send! peer (message/message "CAP" "*" "ACK" "sasl"))
       (when-not (= mechanism (message/param (transport/read-message! peer) 0))
         (throw (ex-info "Wrong SASL mechanism" {})))
       (transport/send! peer (message/message "AUTHENTICATE" "+"))
       (let [first (receive-auth! peer)]
         (if (= mechanism "EXTERNAL")
           (when-not (= "certificate-user" first) (throw (ex-info "Wrong EXTERNAL identity" {})))
           (let [state (scram-server-first algorithm first)]
             (doseq [chunk (sasl/chunks (sasl/bytes (:server-first state)))]
               (transport/send! peer (message/message "AUTHENTICATE" chunk)))
             (let [final (scram-server-final state (receive-auth! peer))]
               (doseq [chunk (sasl/chunks (sasl/bytes final))]
                 (transport/send! peer (message/message "AUTHENTICATE" chunk)))
               (receive-auth! peer)))))
       (transport/send! peer (message/message "903" "test" "SASL success"))
       (transport/read-message! peer)
       (transport/send! peer (message/message "001" "test" "Welcome"))
       (while (transport/read-message! peer))
       (catch Exception e (swap! errors conj e))))))

(deftest scram-256-and-512-interoperate-with-jdk-verifier
  (doseq [[mechanism algorithm] [["SCRAM-SHA-256" "SHA256"] ["SCRAM-SHA-512" "SHA512"]]]
    (let [errors (atom []) srv (mock-auth-server! {} mechanism algorithm errors)
          c (client/start! {:port (:port srv) :nick "test" :allow-insecure-auth? true
                            :sasl {:mechanism mechanism :username "user" :password "pencil"}})]
      (try
        (is (= c (client/await-ready! c)))
        (is (:authenticated? @(:state c)))
        (is (empty? @errors))
        (finally (client/close! c) (transport/stop! srv))))))

(deftest sasl-validation-and-chunking
  (let [plain (sasl/mechanism {:username "alice" :password "s3cr3t"})
        external (sasl/mechanism {:mechanism "EXTERNAL"})]
    (is (= "\u0000alice\u0000s3cr3t" (String. ^bytes (sasl/next! plain (byte-array 0)) StandardCharsets/UTF_8)))
    (is (= [] (vec (sasl/next! external (byte-array 0)))))
    (is (:complete? @(:state plain))))
  (is (= ["+"] (sasl/chunks (byte-array 0))))
  (is (= [400 1] (mapv count (sasl/chunks (byte-array 300)))))
  (doseq [challenge ["r=wrong,s=c2FsdA==,i=4096" "r=wrong,s=???,i=4096"]]
    (let [m (sasl/mechanism {:mechanism "SCRAM-SHA-256" :username "user" :password "pencil"})]
      (sasl/next! m (byte-array 0))
      (is (thrown? Exception (sasl/next! m (sasl/bytes challenge))))))
  (doseq [iterations [1 1000001]]
    (let [m (sasl/mechanism {:mechanism "SCRAM-SHA-256" :username "user" :password "pencil"})
          first (String. ^bytes (sasl/next! m (byte-array 0)) StandardCharsets/UTF_8)
          nonce (second (re-find #",r=(.+)$" first))]
      (is (thrown? Exception (sasl/next! m (sasl/bytes (str "r=" nonce "server,s=c2FsdA==,i=" iterations)))))))
  (let [m (sasl/mechanism {:mechanism "SCRAM-SHA-512" :username "user" :password "pencil"})
        first (String. ^bytes (sasl/next! m (byte-array 0)) StandardCharsets/UTF_8)
        state (scram-server-first "SHA512" first)]
    (sasl/next! m (sasl/bytes (:server-first state)))
    (is (thrown? Exception (sasl/next! m (sasl/bytes "v=AAAA"))))
    (is (not (:complete? @(:state m))))))

(deftest tls-certificates-hostname-verification-and-external
  (let [dir (support/temp-dir)]
    (try
      (let [path (support/key-store! dir)
            context (transport/tls-context {:key-store path :key-password "changeit" :trust-store path :trust-password "changeit"})
            srv (server/start! {:ssl-context context})
            c (client/start! {:host "localhost" :port (:port srv) :nick "secure" :tls? true :ssl-context context})
            bad (client/start! {:host "127.0.0.1" :port (:port srv) :nick "bad" :tls? true :ssl-context context})
            untrusted (client/start! {:host "localhost" :port (:port srv) :nick "untrusted" :tls? true})]
        (try
          (is (= c (client/await-ready! c)))
          (is (thrown? Exception (client/await-ready! bad)))
          (is (thrown? Exception (client/await-ready! untrusted)))
          (finally (doseq [c [c bad untrusted]] (client/close! c)) (server/stop! srv)))
        (let [errors (atom [])
              srv (mock-auth-server! {:ssl-context context :need-client-auth? true} "EXTERNAL" nil errors)
              c (client/start! {:host "localhost" :port (:port srv) :nick "test" :tls? true :ssl-context context
                                :sasl {:mechanism "EXTERNAL" :authzid "certificate-user"}})]
          (try
            (is (= c (client/await-ready! c)))
            (is (:authenticated? @(:state c)))
            (is (empty? @errors))
            (finally (client/close! c) (transport/stop! srv)))))
      (finally (support/delete-temp! dir)))))

(deftest bounded-peer-writes
  (let [accepted (promise) srv (transport/listen! {:queue-size 2} #(do (deliver accepted %) (while (transport/read-message! %))))
        socket (Socket. "127.0.0.1" (:port srv))]
    (try
      (let [peer (deref accepted 2000 nil)]
        (is (some? peer))
        (.setSendBufferSize ^Socket (:socket peer) 1024)
        (is (thrown? clojure.lang.ExceptionInfo
                     (dotimes [_ 20000] (transport/send! peer (message/message "NOTICE" "x" (apply str (repeat 450 "x")))))))
        (is @(:closed? peer)))
      (finally (.close socket) (transport/stop! srv)))))

(deftest multiline-and-dynamic-cap-negotiation
  (let [events (atom []) errors (atom [])
        srv (transport/listen!
             {} (fn [peer]
                  (try
                    (dotimes [_ 3] (transport/read-message! peer))
                    (transport/send! peer (message/message "CAP" "*" "LS" "*" "server-time"))
                    (transport/send! peer (message/message "CAP" "*" "LS" "message-tags"))
                    (swap! events conj (transport/read-message! peer))
                    (transport/send! peer (message/message "CAP" "*" "ACK" "server-time message-tags"))
                    (swap! events conj (transport/read-message! peer))
                    (transport/send! peer (message/message "001" "caps" "Welcome"))
                    (transport/send! peer (message/message "CAP" "caps" "NEW" "echo-message"))
                    (swap! events conj (transport/read-message! peer))
                    (transport/send! peer (message/message "CAP" "caps" "ACK" "echo-message"))
                    (transport/send! peer (message/message "CAP" "caps" "DEL" "message-tags"))
                    (transport/send! peer (message/message "PING" "sync"))
                    (swap! events conj (transport/read-message! peer))
                    (while (transport/read-message! peer))
                    (catch Exception e (swap! errors conj e)))))
        c (client/start! {:port (:port srv) :nick "caps"})]
    (try
      (client/await-ready! c)
      (is (support/eventually #(= 4 (count @events))))
      (is (= ["REQ" "server-time message-tags"] (:params (first @events))))
      (is (= ["END"] (:params (second @events))))
      (is (= ["REQ" "echo-message"] (:params (nth @events 2))))
      (is (= "PONG" (:command (nth @events 3))))
      (is (= #{"server-time" "echo-message"} (:caps @(:state c))))
      (is (not (contains? (:advertised @(:state c)) "message-tags")))
      (is (empty? @errors))
      (finally (client/close! c) (transport/stop! srv)))))

(deftest pending-handshake-and-initial-registration-can-be-stopped
  (let [srv (transport/listen! {} #(while (transport/read-message! %)))
        tls (client/start! {:host "localhost" :port (:port srv) :nick "tlswait" :tls? true})
        registration (client/start! {:port (:port srv) :nick "regwait" :registration-timeout-ms 100})]
    (try
      (is (support/eventually #(some? (:dial-socket @(:state tls)))))
      (is (= :stopped (client/close! tls)))
      (is (thrown? Exception (client/await-ready! registration 2000)))
      (is (= :stopped (deref (:done registration) 2000 :timeout)))
      (finally (client/close! tls) (client/close! registration) (transport/stop! srv)))))
