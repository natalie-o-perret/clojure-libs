(ns clojure-libs.protocols.ftp.client.ftps
  (:require [clojure-libs.protocols.ftp.client :as client]))

(defn connect
  "Connect with explicit FTPS by default, or pass :tls :implicit."
  [options]
  (when (and (contains? options :tls) (not (#{:explicit :implicit} (:tls options))))
    (throw (ex-info "FTPS requires explicit or implicit TLS" {})))
  (client/connect (merge {:tls :explicit} options)))
