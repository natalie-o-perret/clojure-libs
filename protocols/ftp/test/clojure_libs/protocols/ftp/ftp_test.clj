(ns clojure-libs.protocols.ftp.ftp-test
  (:require [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io EOFException StringReader]))

(deftest command-wire
  (is (= {:name "USER" :arg "alice"} (ftp/parse-command "user alice\r\n")))
  (is (= {:name "NOOP" :arg ""} (ftp/parse-command "NOOP")))
  (is (= "STOR a file.txt\r\n" (ftp/format-command "stor" "a file.txt")))
  (is (= "PASS  leading space\r\n" (ftp/format-command (ftp/parse-command "PASS  leading space"))))
  (doseq [line ["" " USER a" "USER\ta" "USER a\nQUIT" "USER a\r\nQUIT\r\n"
                "PASS a\u0000b" "USER\r\n\r\n" (str "USER " (apply str (repeat 8192 "a")))]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/parse-command line))))
  (doseq [[name arg] [["USER\r\nQUIT" "a"] ["USER" "a\r\nQUIT"] ["PASS" "x\u007f"]]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/format-command name arg)))))

(deftest reply-wire
  (is (= "220 ready\r\n" (ftp/format-reply (ftp/new-reply 220 "ready"))))
  (let [reply (ftp/new-multiline 211 "Features" " UTF8" "End")]
    (is (= "211-Features\r\n211- UTF8\r\n211 End\r\n" (ftp/format-reply reply)))
    (is (= reply (ftp/parse-reply (ftp/format-reply reply)))))
  (testing "RFC continuations can be unprefixed and contain other numeric codes"
    (let [reply (ftp/parse-reply "211-Features\r\n UTF8\r\n123 not the terminator\r\n211 End\r\n")]
      (is (= ["Features" " UTF8" "123 not the terminator" "End"] (:lines reply)))
      (is (= "End" (:text reply)))))
  (with-open [reader (StringReader. "220 Ready\r\n221 Bye\r\n")]
    (is (= 220 (:code (ftp/read-reply reader))))
    (is (= 221 (:code (ftp/read-reply reader))))
    (is (thrown? EOFException (ftp/read-reply reader))))
  (doseq [wire ["220 Ready" "220-x\r\nother\r\n" "220 x\r"]]
    (is (thrown? Exception (ftp/parse-reply wire))))
  (doseq [wire ["abc Ready\r\n" "099 x\r\n" "600 x\r\n" "220x\r\n" "220 x\n"
                "220 x\r\n221 y\r\n" "220 x\u0000y\r\n" "220 x\ty\r\n"
                (str "220 " (apply str (repeat 8192 "x")) "\r\n")
                (str "211-x\r\n" (apply str (repeat 1000 "x\r\n")) "211 End\r\n")]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/parse-reply wire))))
  (is (thrown? clojure.lang.ExceptionInfo (ftp/new-reply 220 "x\r\n230 logged in")))
  (is (ftp/positive? {:code 350}))
  (is (not (ftp/positive? {:code 150})))
  (is (ftp/permanent? {:code 550})))

(deftest passive-and-active-addresses
  (is (= {:host "127.0.0.1" :port 1930}
         (ftp/parse-pasv-reply {:code 227 :text "Entering Passive Mode (127,0,0,1,7,138)"})))
  (doseq [text ["x (|||6446|)" "x (|||6446)" "x (!!!6446!)"]]
    (is (= 6446 (ftp/parse-epsv-reply {:code 229 :text text}))))
  (is (= "127,0,0,1,255,255" (ftp/format-port "127.0.0.1" 65535)))
  (is (= "|1|127.0.0.1|21|" (ftp/format-eprt "1" "127.0.0.1" 21)))
  (is (= "|2|::1|21|" (ftp/format-eprt 2 "::1" 21)))
  (doseq [host ["abcdef" "deadbeef" "127" "localhost"]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/format-eprt 2 host 2121))))
  (doseq [text ["x" "(|||0|)" "(|||65536|)" "(|||foo|)" "(||6446|)" "(|||21||)"]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/parse-epsv-reply {:code 229 :text text}))))
  (doseq [text ["(256,0,0,1,1,1)" "(127,0,0,1,-1,1)" "(127,0,0,1,0,0)" "(1,2,3)"]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/parse-pasv-reply {:code 227 :text text}))))
  (doseq [[host port] [["localhost" 21] ["127.1" 21] ["256.0.0.1" 21] ["127.0.0.1" 0]]]
    (is (thrown? clojure.lang.ExceptionInfo (ftp/format-port host port))))
  (is (thrown? clojure.lang.ExceptionInfo (ftp/format-eprt 3 "::1" 21)))
  (is (thrown? clojure.lang.ExceptionInfo (ftp/parse-pasv-reply {:code 229 :text "(127,0,0,1,1,1)"}))))
