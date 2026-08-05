(ns clojure.incremental.test-runner
  "Entry point for `clj -M:test` and `bb test`. clz runs the same files through
   its own `clz test` runner, so there are no per-runtime test shims — one
   source, three hosts."
  (:require [clojure.test :as t]
            clojure.incremental-test
            clojure.incremental.heap-test
            clojure.incremental.order-maint-test))

(def suites
  ['clojure.incremental.heap-test
   'clojure.incremental.order-maint-test
   'clojure.incremental-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests suites)]
    (System/exit (if (pos? (+ fail error)) 1 0))))
