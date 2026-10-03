# clj-tools-incremental

`tools.incremental` provides self-adjusting computation for Clojure: build a
computation once out of modifiable cells, edit its inputs, and have only the
parts that actually depend on the edit re-execute.

Runs unmodified on **JVM Clojure**, **Babashka**, and **clz**.
No dependencies beyond `clojure.core`.

The project was renamed from `corevector-incremental`. Update git dependencies
to `https://github.com/artmsh/clj-tools-incremental.git` and namespace imports from
`corevector.incremental` to `tools.incremental`, including subnamespaces.
Error identities now use the `:tools.incremental/` prefix.

```clojure
(require '[tools.incremental :as inc])

(def state
  (inc/with-incremental []
    (let [x   (inc/mod 1)
          y   (inc/mod 2)
          out (inc/mod)]
      (inc/read (fn [xv yv] (inc/write! out (+ xv yv))) x y)
      {:x x :y y :out out})))

(inc/deref-mod (:out state))      ;=> 3

(inc/change! (:x state) 10)
(inc/propagate! (:out state))
(inc/deref-mod (:out state))      ;=> 12
```

`read` takes its continuation first and its modifiables after, like multi-arity
`clojure.core/map`. Naming several is exactly the nested reads it replaces —
one dependence edge per modifiable, nested left to right — so the second result
costs one re-execution of the innermost read, not a recomputation
of the whole graph. That is the point: propagation cost scales with the size of
the change, not the size of the computation.

## The model

Write-once modifiables plus eager, priority-queue-driven change propagation —
Acar's self-adjusting computation (CMU-CS-05-129; Acar, Blelloch & Harper,
*Adaptive Functional Programming*, POPL'02).

- **`read` registers a dependence on each of its modifiables and runs its
  continuation immediately**, on their current values in argument order. The
  continuation ends by writing its destination cell. A modifiable's contents
  escape only through a `write!`, which is what keeps the dependence graph
  honest — read a cell with `deref-mod` inside a continuation and the
  dependence goes unrecorded, silently ending incrementality.
- **A write that changes nothing enqueues nothing.** Equality is `=`, or the
  cell's own comparator if it was given one. This pruning is what stops a
  cascade at the first cell whose value did not actually move.
- **`propagate!` re-executes exactly the affected reads, in execution order**,
  splicing fresh sub-traces in place of the obsolete ones. Execution order
  comes from a virtual clock, and the re-execution queue is keyed on it —
  running reads out of order would let a downstream read see a stale upstream
  value.
- **`memo` reuses a recorded sub-trace** instead of re-running its function
  when a memoized call recurs with the same arguments inside a re-executing
  read.

## Imperative versioned modifiables (opt-in)

An escape hatch for algorithms that naturally mutate in place — sorting,
graph traversal, simulation steps — where restructuring into pure
single-write form is awkward or expensive. A cell created with
`versioned-mod` may be written any number of times per run via `reset!`/
`swap!`, Clojure-atom-style, instead of `mod`'s write-once discipline:

```clojure
(inc/with-incremental []
  (let [some-input (inc/mod [1 2 3])
        total (inc/versioned-mod 0)
        out   (inc/mod)]
    (inc/read
      (fn [xs]
        (inc/reset! total 0)                        ; re-execution reset
        (doseq [x xs] (inc/swap! total + x))
        (inc/write! out (inc/deref-mod total)))
      some-input)
    {:out out}))
```

A versioned cell survives re-execution — it is not reset between runs the
way a fresh transient cell would be — so a reader that accumulates into one
must reset it at the top of the reader, as above, or each re-execution piles
its result on top of the last one's.

`write!` refuses a versioned cell (`:tools.incremental/write-on-versioned`)
— `reset!`/`swap!` are its only write path. A `reset!`/`swap!` made from
inside a reader during an active `propagate!` pass cascades to that cell's
own dependents within the same pass, exactly like any other cell's dirty
write; made from the initial `with-incremental` body, it waits for the next
`propagate!`. There is no cycle detection — a `swap!` that re-triggers its
own reader indefinitely hangs the pass, the same risk as a runaway function
passed to a real atom's `swap!`.

Each `reset!`/`swap!` made from the initial body (outside any reader) mints
a permanently-live clock stamp, same as `write!` — a loop of in-body resets
(e.g. driving simulation steps) grows the engine's live-stamp count by one
per call and that space is not reclaimed. Resets made from inside a reader
during `propagate!` do not have this cost: they are reclaimed along with the
rest of that reader's interval on its next re-execution.

## API

| | |
|---|---|
| `(with-incremental [] & body)` | Run `body` in a fresh engine; returns its value. Cells it returns stay usable afterwards. |
| `(mod)` / `(mod v)` / `(mod eq? v)` | Create a cell: unwritten, written, or written with a custom conservative comparator. |
| `(read k m & ms)` | Register a dependence of `k` on each modifiable and run `k` once on their values, in argument order. Returns nil. |
| `(write! m v)` | Write `v` into `m`. Once per cell per run; refuses a versioned cell. |
| `(deref-mod m)` | `m`'s value, recording **no** dependence. For inspection from outside a read. |
| `(change! m v)` | Edit an input between propagations. |
| `(propagate! h)` | Bring the computation up to date. `h` is any cell of it. |
| `(memo f)` | Wrap a self-adjusting function for sub-trace reuse. |
| `(mod? x)` | Is `x` a modifiable? |
| `(versioned-mod v)` / `(versioned-mod eq? v)` | Create an opt-in versioned cell — written via `reset!`/`swap!` any number of times per run. |
| `(versioned? x)` | Is `x` a versioned modifiable? |
| `(reset! m v)` | Write `v` into a versioned `m`. Any number of times per run. |
| `(swap! m f & args)` | `(reset! m (apply f (deref-mod m) args))`. |

`tools.incremental.debug` exposes the engine's accounting — `rerun-count`,
`propagate-churn`, `memo-hits`, `live-reads`, `live-stamps`, `live-mods`,
`live-memo`. It is **not** stable API: depend on relationships between those
numbers (an edited engine's live counts equal a fresh one's; the memoized
variant churns less than the plain one), never on absolute values.

Errors carry a stable programmatic identity in their `ex-data`. Match on
`(:error (ex-data e))`, not on the message:

`:tools.incremental/no-engine`, `/not-modifiable`, `/not-continuation`,
`/unset-mod`, `/write-once`, `/engine-in-use`, `/not-versioned`,
`/write-on-versioned`. One
more, `/interval-invariant`, reports an internal-consistency failure rather
than a misuse — if you ever see it, it is a bug in this library.

## Things that will bite you

**Destination cells must be created with 0-arg `(mod)`.** `(mod v)` records a
write in the current run, so a `write!` to that same cell during the same run
is a second write and throws `:tools.incremental/write-once`. Write-once is
enforced per run: after a `propagate!` begins a new run, the cell is writable
again.

**A conservatively-equal write is a total no-op** — the new value is discarded,
the old one stays, and no write is recorded. So a `write!` following a no-op
write does not trip write-once.

**`read` needs a value.** Reading a cell that has never been written throws
`:tools.incremental/unset-mod`; dependence edges only exist on cells that
already hold something. With several modifiables the reads run left to right,
so an earlier one's continuation has already run by the time a later unset cell
throws.

**The continuation comes first.** `(read m k)`, the argument order this library
used before, throws `:tools.incremental/not-continuation` rather than
failing obscurely later: a modifiable is a map, and maps are `IFn`, so nothing
downstream would notice until it tried to call the cell as a continuation.

**Nest reads shallowly.** `read` runs its continuation inside the caller's
stack frame, so an N-deep chain of nested reads is an N-deep stack — and since
`(read k m1 .. mN)` *is* that chain, one read of N modifiables costs N frames
just the same. Fold wide inputs with a balanced combiner tree (O(log N) deep),
not a linear chain, and do not hand `read` an unbounded collection of cells.
The practical limit depends on the runtime and the continuation body; a read
of 400 modifiables has been verified on all three supported runtimes.

**A run is single-threaded.** The ambient engine is a dynamic var, so an engine
may be created on one thread and edited from another later, but two operations
must never overlap on one engine. Nesting on one thread of control is fine —
a body may `change!` and `propagate!` the graph it is still building. What
throws `:tools.incremental/engine-in-use` is an operation arriving from
outside the running one, which is the shape that corrupts a trace. `future`
conveys dynamic bindings read-only into a new thread on all three runtimes, so
the guard cannot catch every overlap it might create; it catches the ones
reaching the engine without the ambient binding.

**`memo` is not `memoize`.** It serves a hit only while propagation is
re-executing a read, and a hit returns the value the function returned last
time *without* re-running it. So the function's return value must depend on its
arguments alone. Deriving the return value from a `read` — even indirectly, by
returning `deref-mod` of a cell the body filled — goes stale on a hit, and
nothing is dirty that would fix it. Have the body **write into a cell** and let
downstream `read` that cell instead; then a rescued sub-trace whose own source
changed still re-runs and the update flows through. Two identical calls in one
initial run both miss.

**A reader that throws during `propagate!` poisons the engine.** The exception
surfaces, but the remaining queue is discarded and the dependence graph is left
inconsistent. Rebuild rather than continue.

## Running the tests

Optional `clojure.spec.alpha` definitions live in `.spec/`, outside the default
classpath, and are JVM-only. Load them explicitly with the `:spec` alias:

```sh
clojure -M:spec -e "(require 'tools.incremental.specs.alpha 'tools.incremental.debug.specs.alpha)"
```

Function argument instrumentation requires an explicit
`clojure.spec.test.alpha/instrument` call. Loading the specs also enables the
compiler's argument checks for the `with-incremental` macro. The ordinary
library and three-runtime suite do not load these definitions.

```
script/test-all.sh          # all three runtimes
clojure -M:test             # JVM Clojure (`clj` needs a TTY — its rlwrap
                            #  wrapper aborts under CI)
bb test                     # Babashka
clz -L src -L test test test/
```

The suite is one source, three hosts — no per-runtime shims. It carries the
consistency oracles from the reference implementation's Zig suite: every
incremental result is checked against a from-scratch recomputation (linear
chain, diamond, shared input, switching dependency, randomized multi-edit
batches over sum trees), plus O(change) re-run counts, space-integrity equality
against a freshly built engine, the contained-read-retired-in-the-same-pass
hazard, and the memo acceptance criteria.

## Implementation notes

`tools.incremental.order-maint` is the virtual clock: a Bender-2002
single-level order-maintenance structure, so comparing two points in execution
order is an integer compare while inserting between two adjacent points stays
O(1) amortized.

`tools.incremental.heap` is the dirty queue: an indexed binary min-heap keyed
on clock position. The index is what lets a retired read be pulled out of the
middle of the queue. That matters for more than tidiness — the reference
implementation instead leaves retired reads in the queue to be skipped on pop,
which forces a full re-heapify whenever the clock renumbers its tags, because a
retired stamp's tag is frozen while every live tag moves. Holding only live
stamps removes the hazard rather than guarding it: renumbering rewrites tags in
list order, so it never changes the relative order of the items in the queue.

Nodes are atoms holding maps. Atoms compare and hash by identity on all three
runtimes, which is what makes a node usable as a map key and what stops `=`
from recursing forever through the graph's reference cycles.

This is a port of clz's native engine (`src/runtime/incremental.zig`), not a
translation of it. Two deliberate divergences follow from having a garbage
collector: there are no free-lists, pooling, or deferred reclamation — what
survives is the *liveness accounting* those served, since history-independent
space is a correctness property the oracles check — and a key comparison that
throws propagates rather than degrading to a cache miss.

## License

Apache License 2.0.
