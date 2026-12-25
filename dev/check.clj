(ns check
  (:require [test-runner :as runner]))

(defn -main [& _]
  (let [names (sort (runner/namespaces (map #(str % "/src") runner/modules)))]
    (doseq [name names] (require name))
    (println "Loaded" (count names) "production namespaces")
    (shutdown-agents)))
