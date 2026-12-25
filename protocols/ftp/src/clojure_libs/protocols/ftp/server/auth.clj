(ns clojure-libs.protocols.ftp.server.auth
  (:require [clojure-libs.protocols.ftp.ftp :as ftp]
            [clojure-libs.protocols.ftp.server.fs :as fs]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util Locale]
           [org.apache.ftpserver.ftplet AuthenticationFailedException UserManager]
           [org.apache.ftpserver.usermanager UsernamePasswordAuthentication]
           [org.apache.ftpserver.usermanager.impl BaseUser ConcurrentLoginPermission
            TransferRatePermission WritePermission]))

(defn- user-key [^String name] (.toLowerCase name Locale/ROOT))

(defn static-users
  "Immutable named users. Passwords are held only in memory. Writes require :write? true."
  [root users]
  (let [root (fs/root-path root)
        rows (reduce
              (fn [rows {:keys [name password home write?]}]
                (ftp/clean-text name)
                (ftp/clean-text password)
                (when-not (or (nil? write?) (boolean? write?))
                  (throw (ex-info "User write? must be a boolean" {})))
                (when (or (str/blank? name) (str/blank? password)
                          (#{"anonymous" "ftp"} (user-key name))
                          (contains? rows (user-key name)))
                  (throw (ex-info "Named users need unique names and non-empty passwords" {})))
                (assoc rows (user-key name)
                       {:password (.getBytes ^String password StandardCharsets/UTF_8)
                        :user (doto (BaseUser.)
                                (.setName name)
                                (.setEnabled true)
                                (.setHomeDirectory (str (fs/home-path root home)))
                                (.setAuthorities (cond-> [(ConcurrentLoginPermission. 0 0)
                                                          (TransferRatePermission. 0 0)]
                                                   write? (conj (WritePermission.)))))}))
              {} users)]
    (when (empty? rows) (throw (ex-info "At least one named FTP user is required" {})))
    (reify UserManager
      (getUserByName [_ name] (:user (get rows (user-key name))))
      (getAllUserNames [_] (into-array String (map #(.getName ^BaseUser (:user %)) (vals rows))))
      (doesExist [_ name] (contains? rows (user-key name)))
      (authenticate [_ authentication]
        (when-not (instance? UsernamePasswordAuthentication authentication)
          (throw (AuthenticationFailedException. "Login incorrect")))
        (let [authentication ^UsernamePasswordAuthentication authentication
              row (get rows (user-key (or (.getUsername authentication) "")))
              password (.getBytes ^String (or (.getPassword authentication) "") StandardCharsets/UTF_8)]
          (if (and row (MessageDigest/isEqual ^bytes (:password row) password))
            (:user row)
            (throw (AuthenticationFailedException. "Login incorrect")))))
      (getAdminName [_] "")
      (isAdmin [_ _] false)
      (save [_ _] (throw (UnsupportedOperationException. "Static users are immutable")))
      (delete [_ _] (throw (UnsupportedOperationException. "Static users are immutable"))))))
