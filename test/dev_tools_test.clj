(ns dev-tools-test
  (:require [clojure.test :refer [deftest is]]
            [test-runner :as runner]))

(deftest namespace-discovery
  (is (= '[check test-runner] (sort (runner/namespaces ["dev"]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing source directory"
                        (runner/namespaces ["not-a-source-directory"]))))
