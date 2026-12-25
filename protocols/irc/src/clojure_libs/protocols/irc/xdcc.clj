(ns clojure-libs.protocols.irc.xdcc
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure-libs.protocols.irc.dcc :as dcc]
            [clojure-libs.protocols.irc.message :as message])
  (:import [java.util Locale]))

(defn parse-size [s]
  (if-let [[_ value unit] (re-matches #"(?i)\s*([0-9]+(?:\.[0-9]+)?)\s*([KMG]?)(?:B)?\s*" s)]
    (try
      (let [n (* (bigdec value) (get {"K" 1024 "M" 1048576 "G" 1073741824} (str/upper-case unit) 1))]
        (if (<= 0 n Long/MAX_VALUE) (long n) -1))
      (catch Exception _ -1)) -1))

(defn parse-list-notice [line]
  (when-let [[_ number gets size filename] (re-find #"#(\d{1,9})\s+(\d{1,9})x\s+\[([^\]]+)\]\s+(.+)" line)]
    {:number (Long/parseLong number) :gets (Long/parseLong gets) :size (parse-size size) :filename (str/trim filename)}))

(defn format-size [size]
  (cond (neg? size) "???"
        (>= size 1073741824) (String/format Locale/ROOT "%.1fG" (object-array [(/ (double size) 1073741824)]))
        (>= size 1048576) (String/format Locale/ROOT "%.1fM" (object-array [(/ (double size) 1048576)]))
        (>= size 1024) (String/format Locale/ROOT "%.1fK" (object-array [(/ (double size) 1024)]))
        :else (str size "B")))

(defn request-message [bot number]
  (when-not (and (integer? number) (pos? number)) (throw (ex-info "Invalid XDCC pack number" {})))
  {:command "PRIVMSG" :params [bot (str "XDCC SEND #" number)]})

(defn bot
  ([options] (bot options 5))
  ([options slots]
   (when-not (<= 1 slots 100) (throw (ex-info "Invalid XDCC slot limit" {})))
   (let [manager (get options :manager (dcc/manager slots))]
     {:packs (atom (sorted-map)) :active (atom []) :slots slots :manager manager
      :options (assoc options :manager manager) :lock (Object.)})))

(defn add-pack! [bot number filename]
  (let [file (io/file filename)]
    (when-not (and (integer? number) (pos? number) (.isFile file))
      (throw (ex-info "Invalid XDCC pack" {})))
    (swap! (:packs bot) assoc number {:number number :path (.getPath file) :filename (.getName file) :size (.length file) :gets 0})))

(defn remove-pack! [bot number] (swap! (:packs bot) dissoc number))
(defn- active [bot]
  (swap! (:active bot) #(vec (remove (fn [session] (#{:completed :failed :cancelled} (:status @(:state session)))) %))))

(defn list-lines [bot]
  (into [(str "Packs: " (count @(:packs bot)) " Slots: " (count (active bot)) "/" (:slots bot))]
        (for [[number pack] @(:packs bot)]
          (str "#" number " " (:gets pack) "x [" (format-size (:size pack)) "] " (:filename pack)))))

(defn request-pack!
  ([bot number] (request-pack! bot number {}))
  ([bot number negotiation]
   (locking (:lock bot)
     (when (>= (count (active bot)) (:slots bot)) (throw (ex-info "No free XDCC slots" {})))
     (let [pack (get @(:packs bot) number)]
       (when-not pack (throw (ex-info "Unknown XDCC pack" {})))
       (let [session (dcc/send! (:path pack) (merge (:options bot) negotiation))]
         (swap! (:active bot) conj session)
         (swap! (:packs bot) update-in [number :gets] inc)
         session)))))

(defn handle-request!
  "Returns IRC response maps and starts a transfer only for an explicitly configured local pack."
  ([bot sender text] (handle-request! bot sender text {}))
  ([bot sender text negotiation]
   (when-not (message/valid-nick? sender) (throw (ex-info "Invalid XDCC requester" {})))
   (cond
     (= "XDCC LIST" (message/upper-case (str/trim text)))
     (mapv #(hash-map :command "NOTICE" :params [sender %]) (list-lines bot))
     :else
     (when-let [[_ number] (re-matches #"(?i)XDCC SEND #?([1-9][0-9]{0,8})" (str/trim text))]
       (let [session (request-pack! bot (Long/parseLong number) negotiation)]
         [{:command "PRIVMSG" :params [sender (:ctcp session)]}])))))

(defn handle-message!
  "Handles direct XDCC requests and owned DCC responses. Send each returned response map.
   send-message! sends negotiation replies without blocking the IRC reader on a transfer."
  [bot msg send-message!]
  (if (dcc/handle-message! (:manager bot) msg)
    []
    (when (and (= "PRIVMSG" (:command msg)) (= 2 (count (:params msg)))
               (message/valid-nick? (message/param msg 0))
               (message/valid-nick? (get-in msg [:prefix :nick])))
      (handle-request! bot (get-in msg [:prefix :nick]) (message/trailing msg)
                       {:peer (get-in msg [:prefix :nick]) :local-nick (message/param msg 0)
                        :origin (:prefix msg) :send-message! send-message!}))))

(defn close! [bot] (doseq [session @(:active bot)] (dcc/cancel! session)))
