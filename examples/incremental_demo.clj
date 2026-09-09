;; corevector.incremental — two-stage incremental sum
;; Run: bb examples/incremental_demo.clj
;;      clojure -M -e "(load-file \"examples/incremental_demo.clj\")"
;;
;; Structure: mid = a+b (stage 1), out = mid+c (stage 2).
;; Changing an upstream input (a) cascades through both stages.
;; Changing a leaf input (c) only re-runs stage 2.

(require '[corevector.incremental :as inc]
         '[corevector.incremental.debug :as debug])

;; Initial run: a=1, b=2, c=3 -> mid=3, out=6
(def state
  (inc/with-incremental []
    (let [a   (inc/mod 1)
          b   (inc/mod 2)
          c   (inc/mod 3)
          mid (inc/mod)
          out (inc/mod)]
      ;; stage 1: mid = a+b
      (inc/read (fn [x y] (inc/write! mid (+ x y))) a b)
      ;; stage 2: out = mid+c
      (inc/read (fn [m z] (inc/write! out (+ m z))) mid c)
      {:a a :b b :c c :mid mid :out out})))

(println "Initial: mid=" (inc/deref-mod (:mid state))
         " out=" (inc/deref-mod (:out state)))

;; Change a (upstream): cascades both stages -> 2 re-runs
(inc/change! (:a state) 10)
(inc/propagate! (:out state))
(println "After a=10: out=" (inc/deref-mod (:out state))
         " re-runs=" (debug/rerun-count (:out state)) "(both stages)")

;; Change c (leaf): only stage 2 re-runs -> 1 more re-run
(inc/change! (:c state) 30)
(inc/propagate! (:out state))
(println "After c=30: out=" (inc/deref-mod (:out state))
         " total-re-runs=" (debug/rerun-count (:out state)) "(stage 2 only this time)")

;; Verify consistency oracle
(let [expected (+ (inc/deref-mod (:a state))
                  (inc/deref-mod (:b state))
                  (inc/deref-mod (:c state)))]
  (println "Oracle check: incremental=" (inc/deref-mod (:out state))
           " from-scratch=" expected
           (if (= (inc/deref-mod (:out state)) expected) "OK" "FAIL")))
