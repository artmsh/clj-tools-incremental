(ns corevector.incremental
  "Self-adjusting computation: build a computation once out of modifiable
   cells, edit its inputs, and have only the parts that actually depend on the
   edit re-execute.

   This is a pure-Clojure port of clz's native SAC engine, which in turn
   implements Acar's eager, priority-queue-driven change propagation (CMU
   CS-05-129; Acar, Blelloch & Harper, \"Adaptive Functional Programming\",
   POPL'02). It runs unmodified on JVM Clojure, Babashka, and clz.

       (require '[corevector.incremental :as inc])

       (def state
         (inc/with-incremental []
           (let [x   (inc/mod 1)
                 y   (inc/mod 2)
                 out (inc/mod)]
             (inc/read (fn [xv yv] (inc/write! out (+ xv yv))) x y)
             {:x x :out out})))

       (inc/deref-mod (:out state))            ;=> 3
       (inc/change! (:x state) 10)
       (inc/propagate! (:out state))
       (inc/deref-mod (:out state))            ;=> 12

   The model is write-once modifiables plus eager propagation:

   - `read` takes its continuation first and its modifiables after, like
     multi-arity `clojure.core/map`. It registers a dependence on each of them
     and runs the continuation immediately. The continuation ends by writing
     its destination cell; a modifiable's contents escape only through a
     `write!`, which is what keeps the dependence graph honest.
   - A write that leaves the value unchanged (by `=`, or by the cell's own
     comparator) enqueues nothing. That pruning is what makes propagation cost
     scale with the size of the change rather than the size of the computation.
   - `propagate!` re-executes exactly the affected reads, in execution order,
     splicing fresh sub-traces in place of the obsolete ones. Execution order
     comes from a virtual clock (`corevector.incremental.order-maint`); the
     re-execution queue is keyed on it.
   - `memo` reuses a recorded sub-trace instead of re-running its function when
     a memoized call recurs with the same arguments inside a re-executing read.
   - `versioned-mod` opts a cell out of write-once: `reset!`/`swap!` may write
     it any number of times per run, Clojure-atom-style.

   Concurrency: a run is single-threaded. The ambient engine is a dynamic var,
   so an engine can be created on one thread and edited from another later, but
   two operations must never overlap on one engine."
  (:refer-clojure :exclude [mod read reset! swap!])
  (:require [corevector.incremental.heap :as heap]
            [corevector.incremental.order-maint :as om]))

;; ── errors ───────────────────────────────────────────────────────────────────

(defn- fail
  "Throw a library error. `kind` is the stable, programmatic identity; match on
   `(:error (ex-data e))`, not on the message."
  [kind message]
  (throw (ex-info message {:error kind})))

;; ── nodes ────────────────────────────────────────────────────────────────────

;; Every node in the graph — engine, cell, read edge, memo table and entry — is
;; a map carrying its kind, wrapping an atom that holds the mutable fields. The
;; kind is readable without dereferencing anything, which is what makes `mod?`
;; a pure test: it has to stay total over arbitrary user values, and a version
;; that dereferenced its argument would force a `delay` or block on a
;; `promise`. The atom supplies identity: two cells holding equal values are
;; still distinct, and `=` stops at the atom instead of recursing through the
;; graph's reference cycles.

(def ^:private TYPE :corevector.incremental/type)

(defn- node [kind initial-fields]
  {TYPE kind :state (atom initial-fields)})

(defn- kind-of [x]
  (when (map? x) (get x TYPE)))

(defn- fields
  "The node's mutable fields, as a map."
  [x]
  @(:state x))

(defn- update-fields! [x f & args]
  (apply clojure.core/swap! (:state x) f args)
  nil)

(defn mod?
  "Is `x` a modifiable?"
  [x]
  (= :modifiable (kind-of x)))

(defn- as-mod [x]
  (if (mod? x)
    x
    (fail :corevector.incremental/not-modifiable "expected a modifiable")))

(defn- without
  "`coll` minus the one element identical to `x`."
  [coll x]
  (vec (remove (fn [y] (identical? y x)) coll)))

;; ── the engine ───────────────────────────────────────────────────────────────

;; The doc lives in the metadata map rather than in a docstring position: clz's
;; `def` does not implement the (def name doc value) arity and would bind the
;; docstring itself as the value.
(def ^{:dynamic true
       :doc "The engine executing the current `with-incremental` body or
             `propagate!` loop. Bound by those two forms only."}
  *engine*
  nil)

(defn- new-engine []
  (node :engine
        {:clock (om/make)
         :dirty (heap/make (fn [edge] (om/tag (:start (fields edge)))))
         :epoch 0
         :reader-depth 0
         :in-propagate? false
         :claim-depth 0
         :rerun-count 0
         :live-reads 0
         :live-transient-mods 0
         :live-memo-entries 0
         :propagate-churn 0
         :memo-hits 0
         ;; Retired during the current pass, decided once it drains: a memo
         ;; rescue can resurrect any of these before then.
         :pending-dead-edges []
         :pending-dead-mods []
         :pending-dead-memo []}))

(defn- require-engine []
  (or *engine*
      (fail :corevector.incremental/no-engine
            "no active engine — wrap the computation in with-incremental")))

(defn engine-of
  "The engine driving `h`'s computation. Internal; `corevector.incremental.debug`
   is the only intended caller."
  [h]
  (:engine (fields (as-mod h))))

(defn- claim!
  "Mark the engine busy for the duration of one operation.

   Nesting on the same thread of control is legal — a body may `propagate!`,
   and `propagate!` re-enters the engine to run readers — so the claim is a
   depth count, not a lock. What it rejects is an operation arriving from
   outside the running one: `future` conveys dynamic bindings read-only into a
   new thread on all three runtimes, which makes an accidental overlap easy to
   write, and a silent overlap corrupts the trace. Being outside the run is
   exactly the case where the ambient engine is not this one."
  [engine]
  (when (and (pos? (:claim-depth (fields engine)))
             (not (identical? *engine* engine)))
    (fail :corevector.incremental/engine-in-use
          "engine is already running an operation"))
  (update-fields! engine update :claim-depth inc))

(defn- release! [engine]
  (update-fields! engine update :claim-depth dec))

(defn- bump-churn
  "Count a read or transient cell created during a propagation pass. A memo
   rescue skips the creation, which is what the count is there to show."
  [engine-fields]
  (if (:in-propagate? engine-fields)
    (update engine-fields :propagate-churn inc)
    engine-fields))

;; ── cells ────────────────────────────────────────────────────────────────────

(defn- conservative-eq
  "True when the write is a no-op and the cascade can be pruned. `eq-fn` is the
   cell's own comparator when it has one, else clojure `=`."
  [eq-fn a b]
  (if eq-fn
    (boolean (eq-fn a b))
    (= a b)))

(defn- update-cell!
  "The one cell-update path, shared by `mod` (with an initial value),
   `versioned-mod`, `write!`, `reset!` and `change!`.

   When the value changes, every read depending on the cell is enqueued and
   detached from the cell — dependents re-establish themselves when they
   re-execute. When it does not change the write is a total no-op: the new
   value is discarded, no write is recorded, and nothing is enqueued. That is
   the pruning rule.

   `stamp?` advances the virtual clock so the next read brackets a fresh
   interval; only meaningful while a run is active.

   O(dependents · log queue) on a change, O(eq) otherwise."
  [engine m v stamp?]
  (let [{:keys [written? value eq-fn out-edges]} (fields m)]
    (when (or (not written?) (not (conservative-eq eq-fn value v)))
      (update-fields! m assoc :value v :written? true
                      :write-epoch (:epoch (fields engine)))
      (let [dirty (:dirty (fields engine))]
        (doseq [e out-edges]
          (heap/push! dirty e)))
      (update-fields! m assoc :out-edges [])))
  (when stamp?
    (om/insert-after-current! (:clock (fields engine))))
  nil)

(defn- mod-impl [eq-fn v write? versioned-flag?]
  (let [engine (require-engine)
        transient? (pos? (:reader-depth (fields engine)))
        m (node :modifiable
                {:value nil
                 :written? false
                 :write-epoch -1
                 :eq-fn eq-fn
                 :out-edges []
                 :engine engine
                 :dead-candidate? false
                 :versioned? versioned-flag?})]
    ;; A body cell's initial write advances the clock. A transient cell defers
    ;; that advance to its birth stamp below, so exactly one stamp is minted
    ;; and it is the birth stamp.
    (when write?
      (update-cell! engine m v (not transient?)))
    (when transient?
      (om/set-owner! (om/insert-after-current! (:clock (fields engine))) m)
      (update-fields! engine (fn [s] (-> s (update :live-transient-mods inc) bump-churn))))
    m))

(defn mod
  "Create a modifiable in the current engine.

   `(mod)` is a fresh unwritten cell — a destination for some read to fill.
   `(mod v)` writes `v` immediately. `(mod eq? v)` additionally installs `eq?`
   as the cell's conservative comparator, used in place of `=` to decide
   whether a later write actually changed anything.

   A destination cell must be created with the 0-arity form: `(mod v)` records
   a write in the current run, so writing it again in that same run trips
   write-once.

   A cell minted inside a read continuation or a memoized call is *transient*:
   it belongs to that sub-computation's interval and is reclaimed when the
   sub-computation is re-executed. A cell minted at the top level of the
   `with-incremental` body is permanent, so handles to it stay valid across
   propagations."
  ([] (mod-impl nil nil false false))
  ([v] (mod-impl nil v true false))
  ([eq? v] (mod-impl eq? v true false)))

(defn versioned-mod
  "Create a versioned modifiable in the current engine: an opt-in imperative
   cell that can be written any number of times per run via `reset!`/`swap!`,
   unlike a plain `mod` cell's write-once discipline. An initial value is
   required — a versioned cell is never in the unset state a plain `(mod)`
   can be.

   `(versioned-mod v)` creates the cell with initial value `v`.
   `(versioned-mod eq? v)` additionally installs `eq?` as the cell's
   conservative comparator — the same role it plays for plain `mod`.

   Only `reset!`/`swap!` may write a versioned cell afterwards; `write!`
   throws `:corevector.incremental/write-on-versioned`."
  ([v] (mod-impl nil v true true))
  ([eq? v] (mod-impl eq? v true true)))

(defn versioned?
  "Is `x` a versioned modifiable — i.e. one created with `versioned-mod`?"
  [x]
  (and (mod? x) (:versioned? (fields x))))

(defn deref-mod
  "`m`'s current value, recording no dependence. For inspection from outside a
   read — inside one, use `read`, or the dependence goes unrecorded and the
   computation stops being self-adjusting."
  [m]
  (let [m (as-mod m)]
    (when-not (:written? (fields m))
      (fail :corevector.incremental/unset-mod "modifiable has no value yet"))
    (:value (fields m))))

(defn write!
  "Write `v` into `m`, ending a changeable computation. Write-once is enforced
   per run: writing the same cell twice within one (re-)execution throws. `m`
   must not be versioned — a versioned cell throws
   `:corevector.incremental/write-on-versioned`; use `reset!`/`swap!` on it
   instead."
  [m v]
  (let [engine (require-engine)
        m (as-mod m)
        {:keys [versioned? written? write-epoch]} (fields m)]
    (when versioned?
      (fail :corevector.incremental/write-on-versioned
            "write! does not apply to a versioned modifiable — use reset!/swap!"))
    (when (and written? (= write-epoch (:epoch (fields engine))))
      (fail :corevector.incremental/write-once
            "modifiable already written in this run"))
    (update-cell! engine m v true)
    nil))

(defn reset!
  "Write `v` into the versioned modifiable `m`, any number of times per run.
   Requires `m` was created with `versioned-mod`; throws
   `:corevector.incremental/not-versioned` otherwise. Unlike `write!`, this
   never trips write-once."
  [m v]
  (let [engine (require-engine)
        m (as-mod m)]
    (when-not (:versioned? (fields m))
      (fail :corevector.incremental/not-versioned
            "reset! requires a versioned modifiable — see versioned-mod"))
    (update-cell! engine m v true)
    nil))

(defn swap!
  "Apply `f` to `m`'s current value plus `args`, and `reset!` the result into
   `m`. `m` must be a versioned modifiable."
  [m f & args]
  (let [m (as-mod m)]
    (when-not (:versioned? (fields m))
      (fail :corevector.incremental/not-versioned
            "swap! requires a versioned modifiable — see versioned-mod"))
    (reset! m (apply f (deref-mod m) args))))

(defn change!
  "Edit an input cell from outside the computation, between propagations.
   Enqueues the affected reads without re-running anything; call `propagate!`
   to bring the computation back up to date."
  [m v]
  (let [m (as-mod m)]
    (update-cell! (:engine (fields m)) m v false)
    nil))

;; ── reads ────────────────────────────────────────────────────────────────────

(defn- edge-present? [m e]
  (boolean (some (fn [x] (identical? x e)) (:out-edges (fields m)))))

(defn- attach-edge! [e]
  (let [src (:src (fields e))]
    (when-not (edge-present? src e)
      (update-fields! src update :out-edges conj e))))

(defn- detach-edge! [e]
  (update-fields! (:src (fields e)) update :out-edges without e))

(defn- with-reader-depth
  "Run `thunk` bracketed as a sub-computation, so cells it mints are transient.
   The depth is restored even when the body throws."
  [engine thunk]
  (update-fields! engine update :reader-depth inc)
  (try
    (thunk)
    (finally
      (update-fields! engine update :reader-depth dec))))

(defn- read-one
  "Register one dependence and run `k` with the modifiable's current value."
  [m k]
  (let [engine (require-engine)
        m (as-mod m)]
    (when-not (:written? (fields m))
      (fail :corevector.incremental/unset-mod "read of a modifiable with no value"))
    (let [clock (:clock (fields engine))
          start (om/insert-after-current! clock)]
      (with-reader-depth engine (fn [] (k (:value (fields m)))))
      (let [end (om/insert-after-current! clock)
            edge (node :edge {:src m :reader k :start start :end end
                              :alive? true :requeue? false})]
        ;; The start stamp points back at its read so the interval walk in
        ;; `propagate!` can recover the read from a stamp.
        (om/set-owner! start edge)
        ;; Registered only now that the body has returned: a write to `m` from
        ;; inside `k` must not enqueue the read that is still running.
        (update-fields! m update :out-edges conj edge)
        (update-fields! engine (fn [s] (-> s (update :live-reads inc) bump-churn)))
        nil))))

(defn- read-many
  "Nest one read per modifiable, then invoke `k` with the collected values in
   argument order."
  [k mods values]
  (read-one (first mods)
            (fn [value]
              (let [values (conj values value)]
                (if-let [more (next mods)]
                  (read-many k more values)
                  (apply k values))))))

(defn read
  "Register dependences of the continuation `k` on modifiables `m` and `ms`,
   run `k` once on their current values in argument order, and bracket the
   whole thing with private intervals on the virtual clock. `k` should end by
   writing its destination.

   The continuation comes first and the modifiables follow, as in multi-arity
   `clojure.core/map`:

       (read (fn [av bv] (write! out (+ av bv))) a b)

   Returns nil — a modifiable's contents leave only through a `write!`.

   Reading several modifiables is exactly the nested reads it replaces: one
   dependence edge and one interval per modifiable, nested left to right. So a
   change to the last argument re-executes only the innermost continuation
   frame, and re-run counts match the hand-nested form.

   Each interval's end stamp is dedicated to its read: it is strictly greater
   than any nested sub-read's end, so reads never alias on their boundary, and
   re-execution can reclaim the whole interval without dangling a sibling's or
   parent's marker.

   `k` runs inside the caller's stack frame, and each modifiable adds one more
   frame — so reading N modifiables nests the stack N deep, exactly as the
   nested reads would have. Fold wide inputs with a balanced combiner tree, not
   a linear chain, and do not pass an unbounded collection here."
  [k m & ms]
  (when (mod? k)
    (fail :corevector.incremental/not-continuation
          "read takes the continuation first: (read k m & ms)"))
  (when-not (ifn? k)
    (fail :corevector.incremental/not-continuation
          "read expects a continuation function as its first argument"))
  (read-many k (into [(as-mod m)] (map as-mod) ms) [])
  nil)

;; ── interval walks ───────────────────────────────────────────────────────────

(defn- walk-interval
  "Apply `(f stamp last?)` to each stamp from `from` through `to` inclusive,
   following the successor captured *before* `f` runs. Both callers mutate the
   list as they go — one unlinks each stamp, the other relinks it elsewhere —
   and reading the successor afterwards would walk the new list.

   Stops at `to`, or at the end of the chain if `to` is not reachable."
  [from to f]
  (loop [s from]
    (when s
      (let [last? (identical? s to)
            nxt (om/node-next s)]
        (f s last?)
        (when-not last?
          (recur nxt))))))

;; ── memo ─────────────────────────────────────────────────────────────────────

(defn- rescue!
  "Reuse a memo entry's recorded sub-trace instead of re-running its function.

   Every stamp in the entry's interval is re-linked after the current time,
   keeping its identity and its owner, and the reads, transient cells and
   nested entries those stamps own are un-retired. Reads come back *without*
   their continuations being re-invoked — that is the whole saving. A rescued
   read whose own source changed is still owed a re-execution, so it goes back
   on the queue; that fusion with change propagation is what keeps the result
   correct.

   Nested entries are adopted by containment, with no key check of their own.
   Rescuing clears the entry's retired flag, so one entry serves at most one
   call per pass: N in-window calls on the same key consume N recorded entries,
   and a surplus call misses and records afresh.

   O(interval)."
  [engine entry]
  (let [clock (:clock (fields engine))
        dirty (:dirty (fields engine))]
    (walk-interval
      (:ts (fields entry)) (:te (fields entry))
      (fn [s _last?]
        (om/relink-after-current! clock s)
        (when-let [owned (om/owner s)]
          (case (kind-of owned)
            :edge (when-not (:alive? (fields owned))
                    (update-fields! owned assoc :alive? true)
                    (attach-edge! owned)
                    ;; It was pulled out of the dirty queue when it was
                    ;; retired, because its source had changed.
                    (when (:requeue? (fields owned))
                      (update-fields! owned assoc :requeue? false)
                      (heap/push! dirty owned)))
            (:modifiable :memo-entry) (update-fields! owned assoc :dead-candidate? false)
            nil))))
    ;; Liveness accounting is by omission: the post-pass sweep skips whatever
    ;; is no longer flagged. Adding counts back here would double-count.
    (update-fields! entry assoc :dead-candidate? false)
    (update-fields! engine update :memo-hits inc)))

(defn- rescuable-entry
  "The retired entry of `tbl` recorded under `k`, if this pass has one. Only
   entries the current pass retired are eligible, and that membership *is* the
   memo window: it says the entry's interval lay inside the read being
   re-executed."
  [tbl k]
  (first (filter (fn [en]
                   (let [f (fields en)]
                     (and (:dead-candidate? f) (= (:key f) k))))
                 (:entries (fields tbl)))))

(defn- memo-call [tbl f k]
  (let [engine (require-engine)]
    (if-let [entry (and (:in-propagate? (fields engine))
                        (rescuable-entry tbl k))]
      (do (rescue! engine entry)
          (:result (fields entry)))
      ;; Miss: run f and record the sub-trace it produces. Both bracket stamps
      ;; are dedicated, which makes the interval fully interior and therefore
      ;; walkable by a later rescue.
      (let [clock (:clock (fields engine))
            ts (om/insert-after-current! clock)
            result (with-reader-depth engine (fn [] (apply f k)))
            te (om/insert-after-current! clock)
            entry (node :memo-entry {:key k :result result :ts ts :te te
                                     :table tbl :dead-candidate? false})]
        (om/set-owner! te entry)
        (update-fields! tbl update :entries conj entry)
        (update-fields! engine update :live-memo-entries inc)
        result))))

(defn memo
  "Wrap a self-adjusting function so that re-executing a read can reuse the
   sub-trace of a call it already made, instead of running the function again.
   The key is the realized argument vector, compared with `=`.

   This is not `memoize`: a hit is served only while propagation is
   re-executing a read, and it returns the value the function returned last
   time *without* re-running it. That is sound only for a function whose result
   depends on its arguments alone and which writes only into cells it mints
   itself. Two identical calls in one initial run both miss.

   Must be called inside a run — the table belongs to the engine."
  [f]
  (require-engine)                                          ; a table outside a run is meaningless
  (let [tbl (node :memo-table {:entries []})]
    (fn [& args]
      (memo-call tbl f (vec args)))))

;; ── propagation ──────────────────────────────────────────────────────────────

(defn- retire-read!
  "Mark a read obsolete: detach it from its source and pull it out of the dirty
   queue, remembering whether it was queued so a rescue can put it back."
  [engine e]
  (update-fields! e assoc :alive? false)
  (detach-edge! e)
  (when (heap/remove-item! (:dirty (fields engine)) e)
    (update-fields! e assoc :requeue? true))
  (update-fields! engine update :pending-dead-edges conj e))

(defn- retire-owner! [engine owned]
  (case (kind-of owned)
    :edge (when (:alive? (fields owned))
            (retire-read! engine owned))
    :modifiable (when-not (:dead-candidate? (fields owned))
                  (update-fields! owned assoc :dead-candidate? true)
                  (update-fields! engine update :pending-dead-mods conj owned))
    ;; A retired entry stays in its table: it is exactly what this pass's
    ;; rescues draw on. Only what is still retired at the end is dropped.
    :memo-entry (when-not (:dead-candidate? (fields owned))
                  (update-fields! owned assoc :dead-candidate? true)
                  (update-fields! engine update :pending-dead-memo conj owned))
    nil))

(defn- check-nesting!
  "A stamp strictly inside a retired interval must belong to a read whose own
   interval nests inside it. Anything else means the walk is about to strand a
   start or end marker — an internal-consistency tripwire, not a user error."
  [e r]
  (when (= :edge (kind-of r))
    (let [outer (fields e)
          inner (fields r)]
      (when-not (and (om/before? (:start outer) (:start inner))
                     (not (om/before? (:end outer) (:end inner))))
        (fail :corevector.incremental/interval-invariant
              "read interval is not nested inside the interval being retired")))))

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
  (let [clock (:clock (fields engine))]
    (walk-interval
      (om/node-next (:start (fields e))) (:end (fields e))
      (fn [s last?]
        (when-not last?
          (when-let [owned (om/owner s)]
            (check-nesting! e owned)
            (retire-owner! engine owned)))
        ;; Unlinking leaves the stamp's own successor pointer intact, which is
        ;; the chain a later rescue walks.
        (om/unlink! clock s)))))

(defn- abandon-queue!
  "A reader threw. Retire the read that threw plus whatever is still queued.
   Reclamation does not run, so the engine keeps the retired residue and is
   left inconsistent — the exception is a signal to rebuild, not to retry."
  [engine e]
  (update-fields! e assoc :alive? false)
  (let [dirty (:dirty (fields engine))]
    (loop []
      (when-let [q (heap/pop-min! dirty)]
        (update-fields! q assoc :alive? false)
        (recur)))))

(defn- reclaim!
  "Account for everything still retired now that the queue has drained. A memo
   rescue cleared these flags on whatever it resurrected, so those are skipped
   and stay live. Memory itself is the host's problem — this maintains only the
   liveness counts that make space history-independent."
  [engine]
  (let [{:keys [pending-dead-edges pending-dead-mods pending-dead-memo]} (fields engine)]
    (doseq [e pending-dead-edges]
      (when-not (:alive? (fields e))
        (update-fields! engine update :live-reads dec)))
    (doseq [c pending-dead-mods]
      (when (:dead-candidate? (fields c))
        (update-fields! engine update :live-transient-mods dec)))
    (doseq [en pending-dead-memo]
      (when (:dead-candidate? (fields en))
        (update-fields! (:table (fields en)) update :entries without en)
        (update-fields! engine update :live-memo-entries dec)))
    (update-fields! engine assoc
                    :pending-dead-edges []
                    :pending-dead-mods []
                    :pending-dead-memo [])))

(defn- rerun! [engine e]
  (let [clock (:clock (fields engine))]
    ;; A new epoch lets the re-executed reader write its destination again
    ;; without tripping write-once. One epoch per re-execution, so each
    ;; destination is writable exactly once within it.
    (update-fields! engine (fn [s] (-> s (update :epoch inc) (update :rerun-count inc))))
    (om/set-current! clock (:start (fields e)))
    (try
      (with-reader-depth engine
        (fn [] ((:reader (fields e)) (:value (fields (:src (fields e)))))))
      (catch Exception ex
        (abandon-queue! engine e)
        (throw ex)))
    ;; Re-bracket with a fresh private end stamp and put the edge back on its
    ;; source. The edge is reused, not replaced: its identity is what the queue
    ;; and the stamps refer to.
    (update-fields! e assoc :end (om/insert-after-current! clock))
    (attach-edge! e)
    (update-fields! e assoc :alive? true)))

(defn- propagate-loop! [engine]
  (let [dirty (:dirty (fields engine))]
    (loop []
      (when-let [e (heap/pop-min! dirty)]
        (when (:alive? (fields e))
          (retire-interval! engine e)
          (rerun! engine e))
        (recur)))))

(defn propagate!
  "Bring the computation back up to date after `change!` edits, re-executing
   exactly the affected reads in execution order. `h` is any modifiable of the
   computation; it names the engine to drive.

   O(re-executed reads · log queue), plus O(interval) to retire each
   re-executed read's obsolete sub-trace."
  [h]
  (let [engine (engine-of h)]
    (claim! engine)
    (try
      (binding [*engine* engine]
        (update-fields! engine assoc :propagate-churn 0 :in-propagate? true)
        (try
          (propagate-loop! engine)
          (reclaim! engine)
          (finally
            (update-fields! engine assoc :in-propagate? false))))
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
  `(corevector.incremental/call-with-incremental (fn [] ~@body)))
