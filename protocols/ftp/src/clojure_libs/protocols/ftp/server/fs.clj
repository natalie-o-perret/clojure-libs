(ns clojure-libs.protocols.ftp.server.fs
  "Rooted native filesystem with symlink access disabled. Not an OS sandbox."
  (:require [clojure.java.io :as io])
  (:import [java.io File]
           [java.nio.file Files LinkOption Path]
           [org.apache.ftpserver.filesystem.nativefs.impl NativeFileSystemView NativeFtpFile]
           [org.apache.ftpserver.ftplet FileSystemFactory FileSystemView FtpException FtpFile User]))

(defn root-path [root]
  (when-not root (throw (ex-info "A filesystem root is required" {})))
  (let [path (.toRealPath (.toPath (io/file root)) (make-array LinkOption 0))]
    (when-not (Files/isDirectory path (make-array LinkOption 0))
      (throw (ex-info "FTP root must be an existing directory" {})))
    path))

(defn home-path [^Path root home]
  (let [relative (.toPath (io/file (or home ".")))
        path (.normalize (.resolve root relative))]
    (when (or (.isAbsolute relative) (not (.startsWith path root)))
      (throw (ex-info "User home must be relative to the FTP root" {})))
    (let [actual (root-path (.toFile path))]
      (when-not (.startsWith actual root) (throw (ex-info "User home escapes FTP root" {})))
      actual)))

(defn- safe? [^Path root ^File file]
  (let [path (.normalize (.toAbsolutePath (.toPath file)))]
    (and (.startsWith path root)
         (.startsWith (.toPath (.getCanonicalFile file)) root)
         (not-any? #(Files/isSymbolicLink ^Path %)
                   (take-while #(and % (.startsWith ^Path % root))
                               (iterate #(some-> ^Path % .getParent) path))))))

(defn- guarded-file [^Path root ^User user ^FtpFile file]
  (let [physical ^File (.getPhysicalFile file)
        allowed? #(safe? root physical)]
    (proxy [NativeFtpFile] [(.getAbsolutePath file) physical user]
      (doesExist [] (and (allowed?) (proxy-super doesExist)))
      (isDirectory [] (and (allowed?) (proxy-super isDirectory)))
      (isFile [] (and (allowed?) (proxy-super isFile)))
      (isReadable [] (and (allowed?) (proxy-super isReadable)))
      (isWritable [] (and (allowed?) (proxy-super isWritable)))
      (isRemovable [] (and (allowed?) (proxy-super isRemovable)))
      (getSize [] (if (allowed?) (proxy-super getSize) 0))
      (getLastModified [] (if (allowed?) (proxy-super getLastModified) 0))
      (setLastModified [time]
        (and (allowed?) (.isWritable ^FtpFile this) (proxy-super setLastModified time)))
      (move [destination]
        (and (.isRemovable ^FtpFile this)
             (safe? root ^File (.getPhysicalFile ^FtpFile destination))
             (proxy-super move destination)))
      (listFiles []
        (when (allowed?)
          (->> (proxy-super listFiles)
               (filter #(safe? root ^File (.getPhysicalFile ^FtpFile %)))
               (mapv #(guarded-file root user %))))))))

(defn factory
  "Every user's home is its virtual root. Optional root also confines custom UserManagers."
  ([] (factory nil))
  ([root]
   (let [boundary (when root (root-path root))]
     (reify FileSystemFactory
       (createFileSystemView [_ user]
         (let [root (root-path (.getHomeDirectory ^User user))
               _ (when (and boundary (not (.startsWith root ^Path boundary)))
                   (throw (FtpException. "User home escapes FTP root")))
               native (NativeFileSystemView. user false)]
           (reify FileSystemView
             (getHomeDirectory [_] (guarded-file root user (.getHomeDirectory native)))
             (getWorkingDirectory [_] (guarded-file root user (.getWorkingDirectory native)))
             (getFile [_ path] (guarded-file root user (.getFile native path)))
             (changeWorkingDirectory [_ path]
               (let [file (.getFile native path)]
                 (and (safe? root ^File (.getPhysicalFile file))
                      (.changeWorkingDirectory native path))))
             (isRandomAccessible [_] true)
             (dispose [_] (.dispose native)))))))))
