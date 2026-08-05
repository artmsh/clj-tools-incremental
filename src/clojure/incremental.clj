(ns clojure.incremental
  "Self-adjusting computation: build a computation once out of modifiable
   cells, edit its inputs, and have only the parts that actually depend on the
   edit re-execute.

   This is a pure-Clojure port of clz's native SAC engine, which in turn
   implements Acar's eager, priority-queue-driven change propagation (CMU
   CS-05-129; Acar, Blelloch & Harper, \"Adaptive Functional Programming\",
   POPL'02). It runs unmodified on JVM Clojure, Babashka, and clz.

       (require '[clojure.incremental :as inc])

       (def state
         (inc/with-incremental []
           (let [x   (inc/mod 1)
                 y   (inc/mod 2)
                 out (inc/mod)]
             (inc/read x (fn [xv]
                           (inc/read y (fn [yv]
                                         (inc/write! out (+ xv yv))))))
             {:x x :out out})))

       (inc/deref-mod (:out state))            ;=> 3
       (inc/change! (:x state) 10)
       (inc/propagate! (:out state))
       (inc/deref-mod (:out state))            ;=> 12

   The model is write-once modifiables plus eager propagation:

   - `read` registers a dependence and runs its continuation immediately. The
     continuation ends by writing its destination cell; a modifiable's contents
     escape only through a `write!`, which is what keeps the dependence graph
     honest.
   - A write that leaves the value unchanged (by `=`, or by the cell's own
     comparator) enqueues nothing. That pruning is what makes propagation cost
     scale with the size of the change rather than the size of the computation.
   - `propagate!` re-executes exactly the affected reads, in execution order,
     splicing fresh sub-traces in place of the obsolete ones. Execution order
     comes from a virtual clock (`clojure.incremental.order-maint`); the
     re-execution queue is keyed on it.
   - `memo` reuses a recorded sub-trace instead of re-running its function when
     a memoized call recurs with the same arguments inside a re-executing read.

   Concurrency: a run is single-threaded. The ambient engine is a dynamic var,
   so an engine can be created on one thread and edited from another later, but
   two operations must never overlap on one engine — attempting that throws
   rather than silently corrupting the graph.

   Nodes are atoms holding maps. Atoms compare and hash by identity on all
   three runtimes, which is what makes a node usable as a map key and what
   stops `=` from recursing through the graph's reference cycles."
  (:refer-clojure :exclude [mod read])
  (:require [clojure.incremental.heap :as heap]
            [clojure.incremental.order-maint :as om]))

;; ── errors ───────────────────────────────────────────────────────────────────

(defn- fail
  "Throw a library error. `kind` is the stable, programmatic identity; match on
   `(:error (ex-data e))`, not on the message."
  [kind message]
  (throw (ex-info message {:error kind})))

;; ── nodes ────────────────────────────────────────────────────────────────────

(def ^:private TYPE :clojure.incremental/type)

(defn- tagged?
  "Is `x` a box of ours of the given kind? Total: a non-derefable `x` is simply
   not one."
  [x kind]
  (and (some? x)
       (try
         (let [v (deref x)]
           (and (map? v) (= kind (get v TYPE))))
         (catch Exception _ false))))

(defn mod?
  "Is `x` a modifiable?"
  [x]
  (tagged? x :modifiable))

(defn- as-mod [x]
  (if (mod? x)
    x
    (fail :clojure.incremental/not-modifiable
          "expected a modifiable")))

;; ── ambient engine ───────────────────────────────────────────────────────────

;; The doc lives in the metadata map rather than in a docstring position: clz's
;; `def` does not implement the (def name doc value) arity and would bind the
;; docstring itself as the value.
(def ^{:dynamic true
       :doc "The engine executing the current `with-incremental` body or
             `propagate!` loop. Bound by those two forms only."}
  *engine*
  nil)

(defn- new-engine []
  (atom {TYPE :engine
         :clock (om/make)
         :dirty (heap/make (fn [edge] (om/tag (:start @edge))))
         :epoch 0
         :reader-depth 0
         :in-propagate? false
         :in-use? false
         :rerun-count 0
         :live-reads 0
         :live-transient-mods 0
         :live-memo-entries 0
         :propagate-churn 0
         :memo-hits 0
         :transient-mods []
         :memo-tables []
         :pending-dead-edges []
         :pending-dead-stamps []
         :pending-dead-mods []
         :pending-dead-memo []}))

(defn- require-engine []
  (or *engine*
      (fail :clojure.incremental/no-engine
            "no active engine — wrap the computation in with-incremental")))

(defn- claim!
  "Take the engine's in-use flag for the duration of one operation. The flag is
   not a lock: it is a best-effort guard against re-entering an engine that is
   already running, which `future` makes possible on every target because it
   conveys the ambient binding read-only into the new thread. A silent overlap
   would corrupt the trace; this turns it into an error."
  [engine]
  (when (:in-use? @engine)
    (fail :clojure.incremental/engine-in-use
          "engine is already running an operation"))
  (swap! engine assoc :in-use? true)
  nil)

(defn- release! [engine]
  (swap! engine assoc :in-use? false)
  nil)

;; ── cells ────────────────────────────────────────────────────────────────────

(defn- conservative-eq
  "True when the write is a no-op and the cascade can be pruned. `eq-fn` is the
   cell's own comparator when it has one, else clojure `=`."
  [eq-fn a b]
  (if eq-fn
    (boolean (eq-fn a b))
    (= a b)))

(defn- update-cell!
  "The one cell-update path, shared by `mod` (with an initial value), `write!`
   and `change!`.

   When the value changes, every read depending on the cell is enqueued and
   detached from the cell — dependents re-establish themselves when they
   re-execute. When it does not change, nothing is enqueued: that is the
   pruning rule.

   `stamp?` advances the virtual clock so the next read brackets a fresh
   interval; only meaningful while a run is active.

   O(dependents · log queue) on a change, O(eq) otherwise."
  [engine m v stamp?]
  (let [{:keys [written? value eq-fn out-edges]} @m]
    (when (or (not written?) (not (conservative-eq eq-fn value v)))
      (swap! m assoc :value v :written? true :write-epoch (:epoch @engine))
      (let [dirty (:dirty @engine)]
        (doseq [e out-edges]
          (heap/push! dirty e)))
      (swap! m assoc :out-edges [])))
  (when stamp?
    (om/insert-after-current! (:clock @engine)))
  nil)

(defn- new-modifiable [engine eq-fn transient?]
  (atom {TYPE :modifiable
         :value nil
         :written? false
         :write-epoch -1
         :eq-fn eq-fn
         :out-edges []
         :engine engine
         :birth nil
         :transient? transient?
         :dead-candidate? false}))

(defn- mod-impl [eq-fn v write?]
  (let [engine (require-engine)
        transient? (pos? (:reader-depth @engine))
        m (new-modifiable engine eq-fn transient?)]
    ;; A body cell's initial write advances the clock. A transient cell defers
    ;; that advance to its birth stamp below, so exactly one stamp is minted
    ;; and it is the birth stamp.
    (when write?
      (update-cell! engine m v (not transient?)))
    (when transient?
      (let [birth (om/insert-after-current! (:clock @engine))]
        (om/set-cell-owner! birth m)
        (swap! m assoc :birth birth)
        (swap! engine (fn [s]
                        (-> s
                            (update :live-transient-mods inc)
                            (update :transient-mods conj m)
                            (update :propagate-churn (if (:in-propagate? s) inc identity)))))))
    m))

(defn mod
  "Create a modifiable in the current engine.

   `(mod)` is a fresh unwritten cell — a destination for some read to fill.
   `(mod v)` writes `v` immediately. `(mod eq? v)` additionally installs `eq?`
   as the cell's conservative comparator, used in place of `=` to decide
   whether a later write actually changed anything.

   A cell minted inside a read continuation or a memoized call is *transient*:
   it belongs to that sub-computation's interval and is reclaimed when the
   sub-computation is re-executed. A cell minted at the top level of the
   `with-incremental` body is permanent."
  ([] (mod-impl nil nil false))
  ([v] (mod-impl nil v true))
  ([eq? v] (mod-impl eq? v true)))

(defn deref-mod
  "`m`'s current value, recording no dependence. For inspection from outside a
   read — inside one, use `read`, or the dependence goes unrecorded and the
   computation stops being self-adjusting."
  [m]
  (let [m (as-mod m)]
    (when-not (:written? @m)
      (fail :clojure.incremental/unset-mod "modifiable has no value yet"))
    (:value @m)))

(defn write!
  "Write `v` into `m`, ending a changeable computation. Write-once is enforced
   per run: writing the same cell twice within one (re-)execution throws."
  [m v]
  (let [engine (require-engine)
        m (as-mod m)]
    (when (and (:written? @m) (= (:write-epoch @m) (:epoch @engine)))
      (fail :clojure.incremental/write-once
            "modifiable already written in this run"))
    (update-cell! engine m v true)
    nil))

(defn change!
  "Edit an input cell from outside the computation, between propagations.
   Enqueues the affected reads without re-running anything; call `propagate!`
   to bring the computation back up to date."
  [m v]
  (let [m (as-mod m)]
    (update-cell! (:engine @m) m v false)
    nil))

;; ── reads ────────────────────────────────────────────────────────────────────

(defn- new-edge [m k start end]
  (atom {TYPE :edge
         :src m
         :reader k
         :start start
         :end end
         :alive? true
         :requeue? false}))

(defn- edge-present? [m e]
  (boolean (some (fn [x] (identical? x e)) (:out-edges @m))))

(defn- detach-edge! [e]
  (swap! (:src @e) update :out-edges
         (fn [v] (vec (remove (fn [x] (identical? x e)) v))))
  nil)

(defn- with-reader-depth
  "Run `thunk` bracketed as a sub-computation, so cells it mints are transient.
   The depth is restored even when the body throws."
  [engine thunk]
  (swap! engine update :reader-depth inc)
  (try
    (thunk)
    (finally
      (swap! engine update :reader-depth dec))))

(defn read
  "Register a dependence of the continuation `k` on modifiable `m`, run `k`
   once on `m`'s current value, and bracket the whole thing with a private
   interval on the virtual clock. `k` should end by writing its destination.

   Returns nil — a modifiable's contents leave only through a `write!`.

   The interval's end stamp is dedicated to this read: it is strictly greater
   than any nested sub-read's end, so reads never alias on their boundary, and
   re-execution can reclaim the whole interval without dangling a sibling's
   or parent's marker."
  [m k]
  (let [engine (require-engine)
        m (as-mod m)]
    (when-not (:written? @m)
      (fail :clojure.incremental/unset-mod "read of a modifiable with no value"))
    (let [clock (:clock @engine)
          start (om/insert-after-current! clock)]
      (with-reader-depth engine (fn [] (k (:value @m))))
      (let [end (om/insert-after-current! clock)
            edge (new-edge m k start end)]
        ;; The start stamp points back at its read so the interval walk in
        ;; `propagate!` can recover the read from a stamp.
        (om/set-owner! start edge)
        (swap! m update :out-edges conj edge)
        (swap! engine (fn [s]
                        (-> s
                            (update :live-reads inc)
                            (update :propagate-churn (if (:in-propagate? s) inc identity)))))
        nil))))

;; ── memo ─────────────────────────────────────────────────────────────────────

(defn- memo-table? [x] (tagged? x :memo-table))

(defn- memo-new []
  (let [engine (require-engine)
        t (atom {TYPE :memo-table :entries [] :engine engine})]
    (swap! engine update :memo-tables conj t)
    t))

(defn- rescue!
  "Reuse a memo entry's recorded sub-trace instead of re-running its function.

   Every stamp in the entry's interval is re-linked after the current time,
   keeping its identity and back-pointers, and the reads, transient cells and
   nested entries those stamps own are un-retired. Reads come back *without*
   their continuations being re-invoked — that is the whole saving. A rescued
   read whose own source changed is still queued, so change propagation fixes
   it up afterwards; that fusion is what keeps the result correct.

   The interval walk follows the frozen successor chain the retirement left
   behind. O(interval)."
  [engine entry]
  (let [clock (:clock @engine)
        dirty (:dirty @engine)
        te (:te @entry)]
    (loop [s (:ts @entry)]
      (when s
        (let [at-end? (identical? s te)
              nxt (om/node-next s)]                     ; frozen; capture before relink
          (om/relink-after-current! clock s)
          (when-let [e (om/owner s)]
            (when-not (:alive? @e)
              (swap! e assoc :alive? true)
              (when-not (edge-present? (:src @e) e)
                (swap! (:src @e) update :out-edges conj e))
              ;; It was pulled out of the dirty queue when it was retired. Its
              ;; source had changed, so it still owes a re-execution.
              (when (:requeue? @e)
                (swap! e assoc :requeue? false)
                (heap/push! dirty e))))
          (when-let [c (om/cell-owner s)]
            (swap! c assoc :dead-candidate? false))
          (when-let [en (om/memo-owner s)]
            (swap! en assoc :dead-candidate? false))
          (when-not at-end?
            (recur nxt)))))
    (swap! entry assoc :dead-candidate? false)
    (swap! engine update :memo-hits inc)
    nil))

(defn- memo-call [tbl f k]
  (let [engine (require-engine)]
    (when-not (memo-table? tbl)
      (fail :clojure.incremental/not-memo-table "expected a memo table"))
    (or
      ;; Hit: only entries collected into this propagation step's retired set
      ;; are eligible, and that membership *is* the memo window — it says the
      ;; entry's interval lay inside the read being re-executed.
      (when (:in-propagate? @engine)
        (when-let [entry (first (filter (fn [en]
                                          (and (:dead-candidate? @en)
                                               (= (:key @en) k)))
                                        (:entries @tbl)))]
          (rescue! engine entry)
          {:result (:result @entry)}))
      ;; Miss: run f and record the sub-trace it produces. Both bracket stamps
      ;; are dedicated, which makes the interval fully interior and therefore
      ;; walkable by a later rescue.
      (let [clock (:clock @engine)
            ts (om/insert-after-current! clock)
            result (with-reader-depth engine (fn [] (apply f k)))
            te (om/insert-after-current! clock)
            entry (atom {TYPE :memo-entry
                         :key k :result result :ts ts :te te
                         :table tbl :dead-candidate? false})]
        (om/set-memo-owner! te entry)
        (swap! tbl update :entries conj entry)
        (swap! engine update :live-memo-entries inc)
        {:result result}))
    ))

(defn memo
  "Wrap a self-adjusting function so that re-executing a read can reuse the
   sub-trace of a call it already made, instead of running the function again.

   The key is the realized argument vector, compared with `=`. Must be called
   inside a run — the table belongs to the engine."
  [f]
  (let [tbl (memo-new)]
    (fn [& args]
      (:result (memo-call tbl f (vec args))))))

;; ── propagation ──────────────────────────────────────────────────────────────

(defn- retire-read!
  "Mark a read obsolete: detach it from its source and pull it out of the dirty
   queue, remembering whether it was queued so a rescue can put it back."
  [engine e]
  (swap! e assoc :alive? false)
  (detach-edge! e)
  (when (heap/remove-item! (:dirty @engine) e)
    (swap! e assoc :requeue? true))
  (swap! engine update :pending-dead-edges conj e)
  nil)

(defn- retire-interval!
  "Delete the obsolete sub-trace of read `e`: everything the clock holds in
   (start, end]. `start` survives — re-execution refills after it; the old
   `end` goes, because re-execution mints a fresh one.

   Reads, transient cells and memo entries owned by stamps strictly inside the
   interval are marked retired and collected. Nothing is discarded here: a memo
   rescue later in this same pass can resurrect any of them, and only what is
   still retired once the queue drains is finally accounted dead.

   O(interval)."
  [engine e]
  (let [clock (:clock @engine)
        te (:end @e)
        ts (:start @e)]
    (loop [s (om/node-next ts)]
      (when s
        (let [at-end? (identical? s te)
              nxt (om/node-next s)]
          (when-not at-end?
            (when-let [r (om/owner s)]
              ;; A stamp interior to the interval must belong to a read whose
              ;; own interval nests inside it. Otherwise the walk is about to
              ;; strand a start or end marker.
              (when-not (and (om/before? ts (:start @r))
                             (not (om/before? te (:end @r))))
                (fail :clojure.incremental/interval-invariant
                      "read interval is not nested inside the interval being retired"))
              (when (:alive? @r)
                (retire-read! engine r)))
            (when-let [c (om/cell-owner s)]
              (when-not (:dead-candidate? @c)
                (swap! c assoc :dead-candidate? true)
                (swap! engine update :pending-dead-mods conj c)))
            (when-let [en (om/memo-owner s)]
              (when-not (:dead-candidate? @en)
                (swap! en assoc :dead-candidate? true)
                (swap! engine update :pending-dead-memo conj en))))
          (om/unlink! clock s)
          (swap! engine update :pending-dead-stamps conj s)
          (when-not at-end?
            (recur nxt)))))))

(defn- abandon-queue!
  "A reader threw. Retire the read that threw plus whatever is still queued, so
   the engine is left consistent rather than half-updated."
  [engine e]
  (swap! e assoc :alive? false)
  (let [dirty (:dirty @engine)]
    (loop []
      (when-let [q (heap/pop-min! dirty)]
        (swap! q assoc :alive? false)
        (recur))))
  nil)

(defn- reclaim!
  "Account for everything still retired now that the queue has drained. A memo
   rescue cleared these flags on whatever it resurrected, so those are skipped
   and stay live. Memory itself is the host's problem — this only maintains the
   liveness counts that make space history-independent."
  [engine]
  (let [{:keys [pending-dead-edges pending-dead-mods pending-dead-memo]} @engine]
    (doseq [e pending-dead-edges]
      (when-not (:alive? @e)
        (swap! engine update :live-reads dec)))
    (doseq [c pending-dead-mods]
      (when (:dead-candidate? @c)
        (swap! engine (fn [s]
                        (-> s
                            (update :transient-mods
                                    (fn [v] (vec (remove (fn [x] (identical? x c)) v))))
                            (update :live-transient-mods dec))))))
    (doseq [en pending-dead-memo]
      (when (:dead-candidate? @en)
        (swap! (:table @en) update :entries
               (fn [v] (vec (remove (fn [x] (identical? x en)) v))))
        (swap! engine update :live-memo-entries dec)))
    (swap! engine assoc
           :pending-dead-edges []
           :pending-dead-stamps []
           :pending-dead-mods []
           :pending-dead-memo [])
    nil))

(defn- propagate-loop! [engine]
  (let [clock (:clock @engine)
        dirty (:dirty @engine)]
    (loop []
      (when-let [e (heap/pop-min! dirty)]
        (when (:alive? @e)
          (let [ts (:start @e)]
            (retire-interval! engine e)
            ;; A new epoch lets the re-executed reader write its destination
            ;; again without tripping the write-once check.
            (swap! engine (fn [s] (-> s (update :epoch inc) (update :rerun-count inc))))
            (om/set-current! clock ts)
            (try
              (with-reader-depth engine (fn [] ((:reader @e) (:value @(:src @e)))))
              (catch Exception ex
                (abandon-queue! engine e)
                (throw ex)))
            ;; Re-bracket with a fresh private end stamp and put the edge back
            ;; on its source. The edge itself is reused, not replaced: its
            ;; identity is what the dirty queue and the stamps refer to.
            (swap! e assoc :end (om/insert-after-current! clock))
            (when-not (edge-present? (:src @e) e)
              (swap! (:src @e) update :out-edges conj e))
            (swap! e assoc :alive? true)))
        (recur)))))

(defn propagate!
  "Bring the computation back up to date after `change!` edits, re-executing
   exactly the affected reads in execution order. `h` is any modifiable of the
   computation; it names the engine to drive.

   O(re-executed reads · log queue), plus O(interval) to retire each
   re-executed read's obsolete sub-trace."
  [h]
  (let [engine (:engine @(as-mod h))]
    (claim! engine)
    (try
      (binding [*engine* engine]
        (swap! engine assoc :propagate-churn 0 :in-propagate? true)
        (try
          (propagate-loop! engine)
          (reclaim! engine)
          (finally
            (swap! engine assoc :in-propagate? false))))
      (finally
        (release! engine)))
    nil))

;; ── running ──────────────────────────────────────────────────────────────────

(defn call-with-incremental
  "Function form of `with-incremental`: runs `thunk` inside a fresh engine and
   returns its value. Cells the thunk returns stay usable afterwards — that is
   how `change!` and `propagate!` reach the computation."
  [thunk]
  (let [engine (new-engine)]
    (claim! engine)
    (try
      (binding [*engine* engine]
        (thunk))
      (finally
        (release! engine)))))

(defmacro with-incremental
  "Run `body` as a self-adjusting computation in a fresh engine and return its
   value. The binding vector is accepted for symmetry with the native clz macro
   and is ignored."
  [_bindings & body]
  `(clojure.incremental/call-with-incremental (fn [] ~@body)))
