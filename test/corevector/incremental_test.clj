(ns corevector.incremental-test
  "Behavioural suite for the SAC engine. Every consistency oracle here has the
   same shape as its counterpart in the native engine's Zig suite: run the
   computation incrementally, then run the same computation from scratch, and
   require the two to agree."
  (:require [corevector.incremental :as inc]
            [corevector.incremental.debug :as dbg]
            [corevector.incremental.order-maint :as om]
            [corevector.incremental.rng :as rng]
            [clojure.test :refer [deftest is testing]]))

(defn- err
  "The library error kind a thunk throws, or nil if it does not throw."
  [thunk]
  (try
    (thunk)
    nil
    (catch Exception e
      (:error (ex-data e)))))

;; ── basics ───────────────────────────────────────────────────────────────────

(deftest read-runs-eagerly-and-writes-its-destination
  (let [state (inc/with-incremental []
                (let [a (inc/mod 1)
                      b (inc/mod 2)
                      out (inc/mod)]
                  ;; deliberately hand-nested rather than `(read k a b)`:
                  ;; the two forms build the identical trace, and both paths
                  ;; must stay exercised
                  (inc/read (fn [x]
                              (inc/read (fn [y] (inc/write! out (+ x y))) b))
                            a)
                  {:out out}))]
    (is (= 3 (inc/deref-mod (:out state))))
    (is (zero? (dbg/rerun-count (:out state))))))

(deftest read-takes-one-modifiable
  (let [state (inc/with-incremental []
                (let [a (inc/mod 3)
                      out (inc/mod)]
                  (inc/read (fn [av] (inc/write! out (* 2 av))) a)
                  {:a a :out out}))]
    (is (= 6 (inc/deref-mod (:out state))))
    (inc/change! (:a state) 4)
    (inc/propagate! (:out state))
    (is (= 8 (inc/deref-mod (:out state))))))

(deftest read-passes-values-in-argument-order
  (testing "the continuation's params line up with the modifiables, left to right"
    ;; The destination collects the values as a vector rather than summing
    ;; them: a commutative combiner would pass even if the order were reversed.
    (let [{:keys [a b c out]}
          (inc/with-incremental []
            (let [a (inc/mod :a) b (inc/mod :b) c (inc/mod :c)
                  out (inc/mod)]
              (inc/read (fn [av bv cv] (inc/write! out [av bv cv])) a b c)
              {:a a :b b :c c :out out}))]
      (is (= [:a :b :c] (inc/deref-mod out)))
      (inc/change! b :B)
      (inc/propagate! out)
      (is (= [:a :B :c] (inc/deref-mod out)) "the middle argument stayed in the middle")
      (inc/change! a :A)
      (inc/change! c :C)
      (inc/propagate! out)
      (is (= [:A :B :C] (inc/deref-mod out))))))

(deftest read-of-many-reruns-only-from-the-earliest-changed-input
  (testing "an edit re-executes the suffix of the chain, not all of it"
    ;; `(read k a b c)` nests a inside-out, so an edit to `c` re-executes only
    ;; the innermost read, while an edit to `a` re-executes the outermost and
    ;; rebuilds the two below it. Either way exactly one recorded read re-runs;
    ;; what differs is how much trace the re-run throws away and recreates,
    ;; which is what `propagate-churn` measures.
    (let [{:keys [a c out]}
          (inc/with-incremental []
            (let [a (inc/mod 1) b (inc/mod 2) c (inc/mod 3)
                  out (inc/mod)]
              (inc/read (fn [av bv cv] (inc/write! out (+ av bv cv))) a b c)
              {:a a :b b :c c :out out}))
          churn-before (dbg/propagate-churn out)]
      (inc/change! c 30)
      (inc/propagate! out)
      (is (= 33 (inc/deref-mod out)))
      (is (= 1 (dbg/rerun-count out)) "only the innermost read re-ran")
      (let [churn-of-last (- (dbg/propagate-churn out) churn-before)]
        (inc/change! a 10)
        (inc/propagate! out)
        (is (= 42 (inc/deref-mod out)))
        (is (= 2 (dbg/rerun-count out)) "and one read re-ran for the first input too")
        (is (> (- (dbg/propagate-churn out) churn-before churn-of-last)
               churn-of-last)
            "but editing the first input rebuilds the two reads nested under it")))))

(deftest with-incremental-returns-the-body-value
  (is (= :done (inc/with-incremental [] :done))))

(deftest mod-predicate
  (let [m (inc/with-incremental [] (inc/mod 1))]
    (is (inc/mod? m))
    (is (not (inc/mod? 5)))
    (is (not (inc/mod? nil)))
    (is (not (inc/mod? (atom {:not :ours}))))))

;; ── consistency oracles ──────────────────────────────────────────────────────

(defn- linear
  "out = ((a + b) * 2) + c, as a two-stage chain. Each stage names both of its
   inputs in one `read` — the multi-modifiable form of the nested reads it
   replaces, and structurally identical to them: same edges, same intervals,
   so the re-run counts below are the same either way."
  []
  (inc/with-incremental []
    (let [a (inc/mod 1) b (inc/mod 2) c (inc/mod 3)
          mid (inc/mod) out (inc/mod)]
      (inc/read (fn [av bv] (inc/write! mid (* 2 (+ av bv)))) a b)
      (inc/read (fn [mv cv] (inc/write! out (+ mv cv))) mid c)
      {:a a :b b :c c :out out})))

(defn- from-scratch-linear [a b c] (+ (* 2 (+ a b)) c))

(deftest consistency-linear-chain
  (let [{:keys [a b c out]} (linear)]
    (is (= (from-scratch-linear 1 2 3) (inc/deref-mod out)))
    (doseq [[cell v] [[a 10] [b 20] [c 30] [a 0] [c 1]]]
      (inc/change! cell v)
      (inc/propagate! out)
      (is (= (from-scratch-linear (inc/deref-mod a) (inc/deref-mod b) (inc/deref-mod c))
             (inc/deref-mod out))
          (str "after setting a cell to " v)))))

(deftest o-change-not-o-computation
  (testing "an edit re-runs only the reads that depend on it"
    (let [{:keys [a c out]} (linear)]
      (inc/change! c 30)
      (inc/propagate! out)
      ;; c feeds the second stage only
      (is (= 1 (dbg/rerun-count out)))
      (inc/change! a 100)
      (inc/propagate! out)
      ;; a feeds stage one, whose write dirties stage two: both re-run
      (is (= 3 (dbg/rerun-count out))))))

(defn- diamond
  "out = (a+b) + (a+c) — both arms share input a."
  []
  (inc/with-incremental []
    (let [a (inc/mod 1) b (inc/mod 2) c (inc/mod 3)
          left (inc/mod) right (inc/mod) out (inc/mod)]
      (inc/read (fn [av bv] (inc/write! left (+ av bv))) a b)
      (inc/read (fn [av cv] (inc/write! right (+ av cv))) a c)
      (inc/read (fn [lv rv] (inc/write! out (+ lv rv))) left right)
      {:a a :b b :c c :out out})))

(defn- from-scratch-diamond [a b c] (+ (+ a b) (+ a c)))

(deftest consistency-diamond
  (let [{:keys [a b c out]} (diamond)]
    (is (= (from-scratch-diamond 1 2 3) (inc/deref-mod out)))
    (doseq [[cell v] [[b 20] [c 30] [a 7] [a 7] [b 1]]]
      (inc/change! cell v)
      (inc/propagate! out)
      (is (= (from-scratch-diamond (inc/deref-mod a) (inc/deref-mod b) (inc/deref-mod c))
             (inc/deref-mod out))))))

(deftest shared-input-change-updates-both-arms
  (let [{:keys [a out]} (diamond)]
    (inc/change! a 10)
    (inc/propagate! out)
    (is (= (from-scratch-diamond 10 2 3) (inc/deref-mod out)))))

(deftest switching-dependency
  (testing "a read whose source depends on a flag rewires when the flag flips"
    (let [{:keys [flag x y out]}
          (inc/with-incremental []
            (let [flag (inc/mod true)
                  x (inc/mod 100)
                  y (inc/mod 200)
                  out (inc/mod)]
              ;; the inner source is chosen from the outer value, so this
              ;; nesting cannot collapse into one multi-modifiable read
              (inc/read (fn [f]
                          (inc/read (fn [v] (inc/write! out v)) (if f x y)))
                        flag)
              {:flag flag :x x :y y :out out}))]
      (is (= 100 (inc/deref-mod out)))
      (inc/change! flag false)
      (inc/propagate! out)
      (is (= 200 (inc/deref-mod out)))
      ;; x is no longer part of the computation: editing it changes nothing
      (inc/change! x 999)
      (inc/propagate! out)
      (is (= 200 (inc/deref-mod out)))
      ;; y is: editing it does
      (inc/change! y 201)
      (inc/propagate! out)
      (is (= 201 (inc/deref-mod out)))
      (inc/change! flag true)
      (inc/propagate! out)
      (is (= 999 (inc/deref-mod out))))))

(deftest unchanged-write-prunes-the-cascade
  (testing "writing an equal value enqueues nothing downstream"
    (let [{:keys [a out downstream-runs]}
          (inc/with-incremental []
            (let [a (inc/mod 1)
                  mid (inc/mod)
                  out (inc/mod)
                  runs (atom 0)]
              ;; mid is a's parity: changing a from 1 to 3 leaves it alone
              (inc/read (fn [av] (inc/write! mid (clojure.core/mod av 2))) a)
              (inc/read (fn [mv] (swap! runs inc) (inc/write! out (* 10 mv))) mid)
              {:a a :out out :downstream-runs runs}))]
      (is (= 1 @downstream-runs))
      (inc/change! a 3)
      (inc/propagate! out)
      (is (= 10 (inc/deref-mod out)))
      (is (= 1 @downstream-runs) "mid did not change, so its reader stayed put")
      (inc/change! a 4)
      (inc/propagate! out)
      (is (= 0 (inc/deref-mod out)))
      (is (= 2 @downstream-runs)))))

(deftest custom-comparator-prunes-propagation
  (testing "a cell's own eq? decides what counts as a change"
    (let [{:keys [a out runs]}
          (inc/with-incremental []
            (let [;; only the sign of a matters downstream
                  a (inc/mod (fn [x y] (= (pos? x) (pos? y))) 1)
                  out (inc/mod)
                  runs (atom 0)]
              (inc/read (fn [av]
                          (swap! runs inc)
                          (inc/write! out (if (pos? av) :pos :non-pos)))
                        a)
              {:a a :out out :runs runs}))]
      (is (= 1 @runs))
      (is (= :pos (inc/deref-mod out)))
      (inc/change! a 9)
      (inc/propagate! out)
      (is (= 1 @runs) "still positive — the comparator says nothing changed")
      (is (= :pos (inc/deref-mod out)))
      (inc/change! a -1)
      (inc/propagate! out)
      (is (= :non-pos (inc/deref-mod out)))
      (is (= 2 @runs)))))

;; ── error paths ──────────────────────────────────────────────────────────────

(deftest engine-required-outside-a-run
  (is (= :corevector.incremental/no-engine (err (fn [] (inc/mod 1)))))
  (let [m (inc/with-incremental [] (inc/mod 1))]
    (is (= :corevector.incremental/no-engine
           (err (fn [] (inc/read (fn [_] nil) m)))))
    (is (= :corevector.incremental/no-engine
           (err (fn [] (inc/write! m 2)))))
    (is (= :corevector.incremental/no-engine (err (fn [] (inc/memo (fn [] nil))))))))

(deftest wrong-argument-types
  (is (= :corevector.incremental/not-modifiable (err (fn [] (inc/deref-mod 5)))))
  (is (= :corevector.incremental/not-modifiable (err (fn [] (inc/change! :nope 1)))))
  (is (= :corevector.incremental/not-modifiable (err (fn [] (inc/propagate! 5)))))
  (is (= :corevector.incremental/not-modifiable
         (err (fn [] (inc/with-incremental [] (inc/read (fn [_] nil) 5))))))
  (is (= :corevector.incremental/not-modifiable
         (err (fn [] (inc/with-incremental []
                       (inc/read (fn [_ _] nil) (inc/mod 1) :nope)))))
      "every modifiable argument is checked, not just the first"))

(deftest read-takes-its-continuation-first
  (testing "the pre-#11 argument order fails where the mistake is made"
    ;; A modifiable is a map, and maps are IFn, so nothing downstream would
    ;; notice `(read m k)` until it tried to call the cell as a continuation.
    (is (= :corevector.incremental/not-continuation
           (err (fn [] (inc/with-incremental []
                         (let [m (inc/mod 1)]
                           (inc/read m (fn [_] nil))))))))
    (is (= :corevector.incremental/not-continuation
           (err (fn [] (inc/with-incremental [] (inc/read 5 (inc/mod 1))))))
        "and a non-callable first argument is rejected before any read runs")))

(deftest unset-cell-cannot-be-observed
  (is (= :corevector.incremental/unset-mod
         (err (fn [] (inc/with-incremental [] (inc/deref-mod (inc/mod)))))))
  (is (= :corevector.incremental/unset-mod
         (err (fn [] (inc/with-incremental []
                       (inc/read (fn [_] nil) (inc/mod))))))))

(deftest write-once-per-run
  (is (= :corevector.incremental/write-once
         (err (fn [] (inc/with-incremental []
                       (let [m (inc/mod)]
                         (inc/write! m 1)
                         (inc/write! m 2)))))))
  (testing "the same cell may be rewritten in a later run"
    (let [{:keys [a out]} (linear)]
      (inc/change! a 2)
      (inc/propagate! out)
      (is (= (from-scratch-linear 2 2 3) (inc/deref-mod out))))))

(deftest editing-inside-the-body-is-legal
  (testing "change! and propagate! from inside the body that built the graph"
    (is (= 420
           (inc/with-incremental []
             (let [a (inc/mod 1) out (inc/mod)]
               (inc/read (fn [av] (inc/write! out (* 10 av))) a)
               (inc/change! a 42)
               (inc/propagate! out)
               (inc/deref-mod out)))))))

(deftest a-nested-run-is-a-separate-engine
  (is (= 7 (inc/with-incremental []
             (inc/with-incremental [] 7)))))

(deftest an-operation-arriving-from-outside-a-run-is-refused
  (testing "the guard catches an overlapping operation, which is what corrupts a trace"
    (let [captured (atom nil)
          out (inc/with-incremental []
                (let [a (inc/mod 1) out (inc/mod)]
                  (inc/read (fn [av] (inc/write! out av)) a)
                  ;; stand in for another thread reaching the engine mid-run:
                  ;; no ambient engine, engine already claimed
                  (reset! captured
                          (binding [inc/*engine* nil]
                            (err (fn [] (inc/propagate! out)))))
                  out))]
      (is (= :corevector.incremental/engine-in-use @captured))
      (is (= 1 (inc/deref-mod out)) "and the run itself completed"))))

(deftest mod-predicate-does-not-force-its-argument
  (testing "a type test must be total over user values, not deref them"
    (let [forced (atom false)
          d (delay (reset! forced true) :forced)]
      (is (not (inc/mod? d)))
      (is (false? @forced) "the delay was not realized"))
    (is (not (inc/mod? (promise))) "and a promise did not block")
    (is (not (inc/mod? (atom {:corevector.incremental/type :modifiable}))))))

(deftest reader-throwing-during-propagate-surfaces
  (let [{:keys [a out]}
        (inc/with-incremental []
          (let [a (inc/mod 1) out (inc/mod)]
            (inc/read (fn [av]
                        (when (= av :boom) (throw (ex-info "boom" {:error :test/boom})))
                        (inc/write! out av))
                      a)
            {:a a :out out}))]
    (inc/change! a :boom)
    (is (= :test/boom (err (fn [] (inc/propagate! out)))))
    (testing "the engine is released, not wedged"
      (is (not= :corevector.incremental/engine-in-use
                (err (fn [] (inc/propagate! out))))))))

;; ── versioned modifiables ────────────────────────────────────────────────────

(deftest versioned-mod-creation-and-predicate
  (inc/with-incremental []
    (let [v (inc/versioned-mod 100)]
      (is (inc/versioned? v))
      (is (inc/mod? v))
      (is (= 100 (inc/deref-mod v)))
      (is (not (inc/versioned? (inc/mod 1))))
      (is (not (inc/versioned? 5))))))

(deftest reset-allows-multiple-writes-per-run
  (inc/with-incremental []
    (let [v (inc/versioned-mod 1)]
      (inc/reset! v 2)
      (inc/reset! v 3)
      (is (= 3 (inc/deref-mod v))))))

(deftest swap-applies-fn-to-current-value
  (inc/with-incremental []
    (let [v (inc/versioned-mod 1)]
      (inc/swap! v + 10)
      (is (= 11 (inc/deref-mod v))))))

(deftest reset-and-swap-require-a-versioned-modifiable
  (is (= :corevector.incremental/not-versioned
         (err (fn [] (inc/with-incremental [] (inc/reset! (inc/mod 1) 2))))))
  (is (= :corevector.incremental/not-versioned
         (err (fn [] (inc/with-incremental [] (inc/swap! (inc/mod 1) inc)))))))

(deftest write-on-a-versioned-cell-throws
  (is (= :corevector.incremental/write-on-versioned
         (err (fn [] (inc/with-incremental [] (inc/write! (inc/versioned-mod 1) 2)))))))

(deftest write-once-still-fires-for-non-versioned-cells
  (testing "regression: the versioned guard does not weaken write!'s existing gate"
    (is (= :corevector.incremental/write-once
           (err (fn [] (inc/with-incremental []
                         (let [m (inc/mod)]
                           (inc/write! m 1)
                           (inc/write! m 2)))))))))

;; ── space integrity ──────────────────────────────────────────────────────────

(defn- counts [h]
  {:reads (dbg/live-reads h)
   :stamps (dbg/live-stamps h)
   :mods (dbg/live-mods h)
   :memo (dbg/live-memo h)})

(deftest read-of-many-is-exactly-the-nested-reads-it-replaces
  (testing "one multi-modifiable read builds the same trace as the hand-nested form"
    ;; This is the claim the migration of the oracles below rests on: `(read k
    ;; a b c)` is nested reads, not a new kind of node, so re-run counts and
    ;; live-space counts must be indistinguishable.
    (let [build (fn [wire]
                  (inc/with-incremental []
                    (let [a (inc/mod 1) b (inc/mod 2) c (inc/mod 3)
                          out (inc/mod)]
                      (wire a b c out)
                      {:a a :b b :c c :out out})))
          flat (build (fn [a b c out]
                        (inc/read (fn [av bv cv] (inc/write! out (+ av (* 10 bv) (* 100 cv))))
                                  a b c)))
          nested (build (fn [a b c out]
                          (inc/read
                            (fn [av]
                              (inc/read
                                (fn [bv]
                                  (inc/read
                                    (fn [cv] (inc/write! out (+ av (* 10 bv) (* 100 cv))))
                                    c))
                                b))
                            a)))]
      (is (= (inc/deref-mod (:out nested)) (inc/deref-mod (:out flat))))
      (is (= (counts (:out nested)) (counts (:out flat)))
          "same reads, stamps, cells and memo entries")
      (doseq [[k v] [[:c 7] [:a 9] [:b 4] [:c 7]]]
        (doseq [s [flat nested]]
          (inc/change! (k s) v)
          (inc/propagate! (:out s)))
        (is (= (inc/deref-mod (:out nested)) (inc/deref-mod (:out flat)))
            (str "after editing " k))
        (is (= (dbg/rerun-count (:out nested)) (dbg/rerun-count (:out flat)))
            (str "same re-run count after editing " k))
        (is (= (counts (:out nested)) (counts (:out flat)))
            (str "same live space after editing " k))))))

(deftest live-counts-are-history-independent-linear
  (testing "an edited engine holds exactly what a from-scratch one holds"
    (let [edited (linear)
          fresh (linear)]
      (dotimes [i 25]
        (inc/change! (:a edited) (clojure.core/mod i 4))
        (inc/change! (:b edited) (clojure.core/mod i 3))
        (inc/propagate! (:out edited)))
      (inc/change! (:a edited) 1)
      (inc/change! (:b edited) 2)
      (inc/propagate! (:out edited))
      (is (= (counts (:out fresh)) (counts (:out edited)))))))

(deftest live-counts-are-history-independent-diamond
  (let [edited (diamond)
        fresh (diamond)]
    (dotimes [i 25]
      (inc/change! (:a edited) (clojure.core/mod i 5))
      (inc/propagate! (:out edited)))
    (inc/change! (:a edited) 1)
    (inc/propagate! (:out edited))
    (is (= (counts (:out fresh)) (counts (:out edited))))))

(deftest transient-cell-minted-in-a-reader-is-reclaimed
  (let [{:keys [a out]}
        (inc/with-incremental []
          (let [a (inc/mod 1) out (inc/mod)]
            (inc/read (fn [av]
                        ;; a cell born inside the read: transient, and its own
                        ;; read cannot join the outer one — the cell does not
                        ;; exist until the outer continuation runs
                        (let [tmp (inc/mod (* 2 av))]
                          (inc/read (fn [tv] (inc/write! out (inc tv))) tmp)))
                      a)
            {:a a :out out}))
        after-first (dbg/live-mods out)]
    (is (= 3 (inc/deref-mod out)))
    (is (= 1 after-first))
    (dotimes [i 20]
      (inc/change! a (+ 2 i))
      (inc/propagate! out))
    (is (= (inc (* 2 (inc/deref-mod a))) (inc/deref-mod out)))
    (is (= after-first (dbg/live-mods out))
        "transient cells do not accumulate across edits")))

(deftest stamp-count-stays-bounded-across-many-edits
  (let [{:keys [a out]} (linear)
        _ (inc/change! a 2)
        _ (inc/propagate! out)
        baseline (dbg/live-stamps out)]
    (dotimes [i 60]
      (inc/change! a (+ 3 i))
      (inc/propagate! out))
    (is (= baseline (dbg/live-stamps out))
        "the virtual clock does not grow with edit history")))

;; ── hazard: a contained read is dirtied and retired in the same pass ─────────

(deftest contained-read-enqueued-and-retired-in-one-pass
  (testing "an inner read whose source also changed must not be run from a stale trace"
    (let [{:keys [outer inner out]}
          (inc/with-incremental []
            (let [outer (inc/mod 1)
                  inner (inc/mod 10)
                  out (inc/mod)]
              ;; the inner read is created *inside* the outer read, so it lives
              ;; in the outer read's interval and is retired when outer re-runs
              ;; hand-nested on purpose: `(read k outer inner)` builds exactly
              ;; this containment, and spelling it out states the hazard
              (inc/read (fn [ov]
                          (inc/read (fn [iv] (inc/write! out (+ ov iv))) inner))
                        outer)
              {:outer outer :inner inner :out out}))]
      (is (= 11 (inc/deref-mod out)))
      ;; dirty both in one pass: the inner read is queued *and* gets retired by
      ;; the outer read's interval delete before its own turn comes up
      (inc/change! outer 2)
      (inc/change! inner 20)
      (inc/propagate! out)
      (is (= 22 (inc/deref-mod out)))
      (dotimes [i 15]
        (inc/change! outer (+ 3 i))
        (inc/change! inner (* 10 (+ 3 i)))
        (inc/propagate! out)
        (is (= (+ (inc/deref-mod outer) (inc/deref-mod inner))
               (inc/deref-mod out)))))))

;; ── memo ─────────────────────────────────────────────────────────────────────

(deftest memo-rescues-a-stable-subcomputation
  (let [{:keys [trig out calls]}
        (inc/with-incremental []
          (let [trig (inc/mod 0)
                base (inc/mod 100)
                out (inc/mod)
                calls (atom 0)
                g (inc/memo (fn [tag]
                              (swap! calls inc)
                              (let [mid (inc/mod)]
                                (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                                (inc/deref-mod mid))))]
            (inc/read (fn [tv] (inc/write! out (+ tv (g 7)))) trig)
            {:trig trig :out out :calls calls}))]
    (is (= 107 (inc/deref-mod out)))
    (is (= 1 @calls))
    (inc/change! trig 1)
    (inc/propagate! out)
    (is (= 108 (inc/deref-mod out)))
    (is (pos? (dbg/memo-hits out)) "the sub-trace was reused")
    (is (= 1 @calls) "and the memoized function was not called again")))

(deftest memo-reduces-churn-versus-a-plain-wrapper
  (let [build (fn [wrap]
                (inc/with-incremental []
                  (let [trig (inc/mod 0)
                        base (inc/mod 100)
                        out (inc/mod)
                        g (wrap (fn [tag]
                                  (let [mid (inc/mod)]
                                    (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                                    (inc/deref-mod mid))))]
                    (inc/read (fn [tv] (inc/write! out (+ tv (g 7)))) trig)
                    {:trig trig :out out})))
        memoized (build inc/memo)
        plain (build identity)]
    (doseq [s [memoized plain]]
      (inc/change! (:trig s) 1)
      (inc/propagate! (:out s)))
    (is (= (inc/deref-mod (:out memoized)) (inc/deref-mod (:out plain)))
        "same answer either way")
    (is (< (dbg/propagate-churn (:out memoized))
           (dbg/propagate-churn (:out plain)))
        "rescuing the sub-trace recreates fewer reads and cells")))

(deftest memo-consistency-over-many-edits
  (let [{:keys [trig base out]}
        (inc/with-incremental []
          (let [trig (inc/mod 0)
                base (inc/mod 100)
                out (inc/mod)
                g (inc/memo (fn [tag]
                              (let [mid (inc/mod)]
                                (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                                (inc/deref-mod mid))))]
            (inc/read (fn [tv] (inc/write! out (+ tv (g 7)))) trig)
            {:trig trig :base base :out out}))]
    (dotimes [i 20]
      (inc/change! trig i)
      (inc/propagate! out)
      (is (= (+ i (inc/deref-mod base) 7) (inc/deref-mod out))
          (str "edit " i)))))

(deftest memo-space-integrity
  (let [build (fn []
                (inc/with-incremental []
                  (let [trig (inc/mod 0)
                        base (inc/mod 100)
                        out (inc/mod)
                        g (inc/memo (fn [tag]
                                      (let [mid (inc/mod)]
                                        (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                                        (inc/deref-mod mid))))]
                    (inc/read (fn [tv] (inc/write! out (+ tv (g 7)))) trig)
                    {:trig trig :out out})))
        edited (build)
        fresh (build)]
    (dotimes [i 15]
      (inc/change! (:trig edited) (inc i))
      (inc/propagate! (:out edited)))
    (inc/change! (:trig edited) 0)
    (inc/propagate! (:out edited))
    (is (= (counts (:out fresh)) (counts (:out edited))))))

(deftest memo-key-is-value-equality
  (testing "structurally equal but distinct keys hit the same entry"
    (let [{:keys [trig out calls]}
          (inc/with-incremental []
            (let [trig (inc/mod 0)
                  base (inc/mod 5)
                  out (inc/mod)
                  calls (atom 0)
                  g (inc/memo (fn [k]
                                (swap! calls inc)
                                (let [mid (inc/mod)]
                                  (inc/read (fn [bv] (inc/write! mid (+ bv (count k)))) base)
                                  (inc/deref-mod mid))))]
              (inc/read (fn [tv] (inc/write! out (+ tv (g (list 1 2 3))))) trig)
              {:trig trig :out out :calls calls}))]
      (is (= 8 (inc/deref-mod out)))
      (inc/change! trig 1)
      (inc/propagate! out)
      (is (= 9 (inc/deref-mod out)))
      (is (= 1 @calls)))))

(deftest body-cells-are-permanent-reader-cells-are-transient
  (let [out (inc/with-incremental []
              (let [a (inc/mod 1)
                    out (inc/mod)]
                (is (zero? (dbg/live-mods out)) "body cells are not counted as transient")
                (inc/read (fn [av]
                            (let [tmp (inc/mod av)]
                              (inc/read (fn [tv] (inc/write! out tv)) tmp)))
                          a)
                out))]
    (is (= 1 (inc/deref-mod out)))
    (is (= 1 (dbg/live-mods out)))))

;; ── randomized oracle fuzz ───────────────────────────────────────────────────

(defn- build-sum-tree
  "A balanced binary sum tree over `n` leaf cells, each internal node reading
   both of its children in one `read`.
   Returns {:leaves [..] :root mod}. This is the shape that stresses interval
   nesting: every internal node's read lives inside no other read, but its
   children's reads are created before it and must stay ordered."
  [n]
  (let [leaves (mapv (fn [i] (inc/mod i)) (range n))]
    (loop [level leaves]
      (if (= 1 (count level))
        {:leaves leaves :root (first level)}
        (recur
          (vec
            (mapcat
              (fn [pair]
                (if (= 2 (count pair))
                  (let [[l r] pair
                        out (inc/mod)]
                    (inc/read (fn [lv rv] (inc/write! out (+ lv rv))) l r)
                    [out])
                  pair))
              (partition-all 2 level))))))))

(defn- sum-of [leaves]
  (reduce + 0 (map inc/deref-mod leaves)))

(deftest edit-reruns-one-leaf-and-its-path-to-the-root
  (testing "the shape a real consumer builds: per-item work, folded log-deep"
    ;; This is how clz.parsing.derivative-incremental assembles a file: one
    ;; cell per form, each parsed by its own read, folded up a balanced
    ;; combiner tree. The property that makes it worth doing is that editing
    ;; one form reparses that form only.
    (let [n 8
          work (atom {})
          {:keys [leaves root]}
          (inc/with-incremental []
            (let [srcs (mapv (fn [i] (inc/mod i)) (range n))
                  ;; one "parse" per source, into its own destination
                  parsed (mapv (fn [s]
                                 (let [dest (inc/mod)]
                                   (inc/read (fn [v]
                                               (swap! work update v (fnil inc 0))
                                               (inc/write! dest (* 100 v)))
                                             s)
                                   dest))
                               srcs)]
              (loop [level parsed]
                (if (= 1 (count level))
                  {:leaves srcs :root (first level)}
                  (recur
                    (vec (mapcat (fn [pair]
                                   (if (= 2 (count pair))
                                     (let [[l r] pair
                                           out (inc/mod)]
                                       (inc/read (fn [lv rv] (inc/write! out (+ lv rv))) l r)
                                       [out])
                                     pair))
                                 (partition-all 2 level))))))))
          total (fn [] (reduce + 0 (map (fn [m] (* 100 (inc/deref-mod m))) leaves)))]
      (is (= (total) (inc/deref-mod root)))
      (reset! work {})
      (inc/change! (nth leaves 3) 99)
      (inc/propagate! root)
      (is (= (total) (inc/deref-mod root)))
      (is (= {99 1} @work)
          "exactly one leaf re-parsed, and only the edited one"))))

(deftest fuzz-sum-tree-matches-from-scratch
  (doseq [seed (range 60)]
    (let [r (rng/make seed)
          n (+ 2 (rng/next-int r 12))
          {:keys [leaves root]} (inc/with-incremental [] (build-sum-tree n))]
      (is (= (sum-of leaves) (inc/deref-mod root)) (str "seed " seed " initial"))
      (dotimes [step 12]
        (let [k (rng/next-int r n)
              v (rng/next-int r 100)]
          (inc/change! (nth leaves k) v)
          (inc/propagate! root)
          (is (= (sum-of leaves) (inc/deref-mod root))
              (str "seed " seed " step " step)))))))

(deftest fuzz-multi-edit-batches
  (testing "several inputs changed before a single propagate"
    (doseq [seed (range 40)]
      (let [r (rng/make seed)
            n (+ 4 (rng/next-int r 10))
            {:keys [leaves root]} (inc/with-incremental [] (build-sum-tree n))]
        (dotimes [_ 8]
          (let [edits (inc (rng/next-int r 4))]
            (dotimes [_ edits]
              (inc/change! (nth leaves (rng/next-int r n)) (rng/next-int r 50)))
            (inc/propagate! root)
            (is (= (sum-of leaves) (inc/deref-mod root)) (str "seed " seed))))))))

(deftest fuzz-under-forced-clock-rebuild
  (testing "renumbering every live tag on every insert keeps results exact"
    ;; This is the test that could falsify the dirty queue's central claim.
    ;; The queue is keyed on clock position, and a rebuild rewrites every live
    ;; tag at once; holding only linked stamps is what is supposed to make that
    ;; safe without re-heapifying. Forcing a rebuild per insert turns a rare
    ;; event into every event.
    (binding [om/*force-rebuild* true]
      (doseq [seed (range 30)]
        (let [r (rng/make seed)
              n (+ 2 (rng/next-int r 8))
              {:keys [leaves root]} (inc/with-incremental [] (build-sum-tree n))]
          (is (= (sum-of leaves) (inc/deref-mod root)) (str "seed " seed " initial"))
          (dotimes [step 8]
            (let [edits (inc (rng/next-int r 3))]
              (dotimes [_ edits]
                (inc/change! (nth leaves (rng/next-int r n)) (rng/next-int r 50)))
              (inc/propagate! root)
              (is (= (sum-of leaves) (inc/deref-mod root))
                  (str "seed " seed " step " step)))))))))

(defn- memo-fusion-graph
  "out <- mid <- (memoized body reading base). The memoized function's result
   depends only on its key; what it computes from `base` it *writes* into a
   cell. That is the shape memo supports, and it is what makes the fusion
   observable: rescuing the body's recorded sub-trace must still leave the read
   of `base` owing a re-execution when `base` changed."
  []
  (inc/with-incremental []
    (let [trig (inc/mod 0)
          base (inc/mod 100)
          mid (inc/mod)
          out (inc/mod)
          g (inc/memo (fn [tag]
                        (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                        :ok))]
      (inc/read (fn [_] (g 7)) trig)
      (inc/read (fn [mv] (inc/write! out mv)) mid)
      {:trig trig :base base :out out})))

(deftest memo-fusion-rescued-read-still-reruns
  (let [{:keys [trig base out]} (memo-fusion-graph)]
    (is (= 107 (inc/deref-mod out)))
    ;; dirty the trigger (which opens the rescue window) and the memoized
    ;; body's own source in the same pass
    (inc/change! trig 1)
    (inc/change! base 200)
    (inc/propagate! out)
    (is (= 207 (inc/deref-mod out)))
    (is (pos? (dbg/memo-hits out)) "the sub-trace was reused, not rebuilt")
    (inc/change! base 300)
    (inc/propagate! out)
    (is (= 307 (inc/deref-mod out)))))

(deftest memo-fusion-under-forced-clock-rebuild
  (testing "rescue relinks stamps, so a requeued read comes back at a new clock position"
    (binding [om/*force-rebuild* true]
      (doseq [seed (range 20)]
        (let [r (rng/make seed)
              {:keys [trig base out]} (memo-fusion-graph)]
          (dotimes [_ 8]
            (inc/change! trig (rng/next-int r 20))
            (when (odd? (rng/next-int r 2))
              (inc/change! base (+ 100 (rng/next-int r 20))))
            (inc/propagate! out)
            (is (= (+ (inc/deref-mod base) 7) (inc/deref-mod out))
                (str "seed " seed))))))))

(deftest memo-hit-is-stale-when-the-result-itself-depends-on-a-read
  (testing "documented limit: a rescue returns the recorded result without re-running"
    ;; Here the memoized function's *return value* is derived from `base`. A
    ;; hit does not re-run the function, and nothing is dirty that would fix
    ;; the returned scalar, so the result goes stale. The reference engine
    ;; behaves identically; the shape in `memo-fusion-graph` is the one to use.
    (let [{:keys [trig base out]}
          (inc/with-incremental []
            (let [trig (inc/mod 0)
                  base (inc/mod 100)
                  out (inc/mod)
                  g (inc/memo (fn [tag]
                                (let [mid (inc/mod)]
                                  (inc/read (fn [bv] (inc/write! mid (+ bv tag))) base)
                                  (inc/deref-mod mid))))]
              (inc/read (fn [tv] (inc/write! out (+ tv (g 7)))) trig)
              {:trig trig :base base :out out}))]
      (is (= 107 (inc/deref-mod out)))
      (inc/change! trig 1)
      (inc/change! base 200)
      (inc/propagate! out)
      (is (= 108 (inc/deref-mod out))
          "stale by design: 208 would require re-running the memoized function"))))

(deftest fuzz-space-integrity-under-edits
  (doseq [seed (range 20)]
    (let [r (rng/make seed)
          n 8
          edited (inc/with-incremental [] (build-sum-tree n))
          fresh (inc/with-incremental [] (build-sum-tree n))]
      (dotimes [_ 15]
        (inc/change! (nth (:leaves edited) (rng/next-int r n)) (rng/next-int r 50))
        (inc/propagate! (:root edited)))
      ;; put the edited engine back on the same values as the fresh one
      (dotimes [i n]
        (inc/change! (nth (:leaves edited) i) i))
      (inc/propagate! (:root edited))
      (is (= (inc/deref-mod (:root fresh)) (inc/deref-mod (:root edited)))
          (str "seed " seed))
      (is (= (counts (:root fresh)) (counts (:root edited)))
          (str "seed " seed)))))

;; ── versioned cells: cascade/pruning behaviour ──────────────────────────────

(deftest versioned-reset-cascades-within-the-same-propagate-pass
  (testing "a reset! inside a reader dirties its own dependents, drained in the same pass"
    (let [{:keys [trig out]}
          (inc/with-incremental []
            (let [trig (inc/mod 0)
                  v (inc/versioned-mod 100)
                  out (inc/mod)]
              (inc/read (fn [tv] (inc/reset! v (+ 100 tv))) trig)
              (inc/read (fn [vv] (inc/write! out vv)) v)
              {:trig trig :out out}))]
      (is (= 100 (inc/deref-mod out)))
      (is (zero? (dbg/rerun-count out)) "nothing has re-run yet")
      (inc/change! trig 5)
      (inc/propagate! out)
      (is (= 105 (inc/deref-mod out))
          "trig's reader reset! v, and v's own reader drained in the same pass")
      (is (= 2 (dbg/rerun-count out))
          "trig's reader plus v's reader, both re-run once"))))

(deftest versioned-no-op-reset-prunes-the-cascade
  (testing "reset! to an equal value enqueues nothing downstream"
    (let [{:keys [trig out runs]}
          (inc/with-incremental []
            (let [trig (inc/mod 1)
                  v (inc/versioned-mod 100)
                  out (inc/mod)
                  runs (atom 0)]
              ;; odd trig resets v to 100 (its own initial value), even to 200
              (inc/read (fn [tv] (inc/reset! v (if (odd? tv) 100 200))) trig)
              (inc/read (fn [vv] (swap! runs inc) (inc/write! out vv)) v)
              {:trig trig :out out :runs runs}))]
      (is (= 1 @runs))
      (inc/change! trig 3) ;; still odd — reset! writes the same value again
      (inc/propagate! out)
      (is (= 1 @runs) "v's reader did not re-run — the reset! was a no-op")
      (is (= 1 (dbg/rerun-count out)) "only trig's own reader re-ran")
      (is (= 100 (inc/deref-mod out))))))

(deftest versioned-reset-outside-a-propagate-pass-waits-for-the-next-one
  (testing "matches change!: a reset! not inside an active propagate! pass dirties
           the cell but does not cascade until propagate! runs"
    (let [{:keys [downstream out]}
          (inc/with-incremental []
            (let [v (inc/versioned-mod 1)
                  out (inc/mod)
                  downstream (atom 0)]
              (inc/read (fn [vv] (swap! downstream inc) (inc/write! out vv)) v)
              ;; a top-level reset!, not from inside a reader — nothing is
              ;; draining the dirty queue during the initial body
              (inc/reset! v 2)
              {:downstream downstream :out out}))]
      (is (= 1 @downstream))
      (is (= 1 (inc/deref-mod out)) "stale until the next propagate!")
      (inc/propagate! out)
      (is (= 2 @downstream))
      (is (= 2 (inc/deref-mod out))))))
