(ns clojure-libs.protocols.sftp.lint-hooks
  (:require [clj-kondo.hooks-api :as api]))

(defn with-directory [{:keys [node]}]
  (let [[_ bindings & body] (:children node)]
    {:node (api/list-node
            (list* (api/token-node 'let)
                   (api/vector-node [(first (:children bindings)) (api/token-node nil)])
                   body))}))
