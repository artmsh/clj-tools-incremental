(ns tools.incremental.test-runner
  "Entry point for `clj -M:test` and `bb test`. clz runs the same files through
   its own `clz test` runner, so there are no per-runtime test shims — one
   source, three hosts."
  (:require [clojure.test :as t]
            tools.incremental-test
            tools.incremental.heap-test
            tools.incremental.order-maint-test))

(def suites
  ['tools.incremental.heap-test
   'tools.incremental.order-maint-test
   'tools.incremental-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests suites)]
    (System/exit (if (pos? (+ fail error)) 1 0))))
