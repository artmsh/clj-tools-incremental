# Imperative versioned modifiables (opt-in) — design

Ticket: corevector-incremental#9 (clj-tools-incremental#9)
(migrated from art/clz#93; original background/motivation there).

## Problem

The engine's pure model enforces one `write!` per modifiable per epoch. Some
algorithms (sorting, graph traversal, simulation steps) naturally produce
intermediate results via repeated in-place mutation and are awkward or
expensive to restructure into pure single-write form. This adds an **opt-in**
escape hatch: a modifiable flagged versioned at creation can be written any
number of times per run via `reset!`/`swap!`, Clojure-atom-style, without
touching the write-once discipline that pure (non-versioned) modifiables keep.

## Locked decisions

1. **Surface:** new `reset!`/`swap!` functions, not a multi-call `write!`.
   `write!`'s existing write-once epoch check is unmodified.
2. **Cascade scope:** a version bump only needs to cascade to dependents
   within an active `propagate!` pass. It does not need to cascade during the
   initial `with-incremental` body (no dirty-queue drain runs there today,
   and none is being added).
3. **Cycle safety:** no cycle detection. A versioned cell's `swap!` can
   re-enqueue its own dependents, including transitively itself; an unbounded
   self-triggering cascade is the caller's responsibility, matching Clojure
   atom's own stance on a runaway `swap!` function.
4. **Creation API:** a new constructor, initial value required (atom-style):
   `(versioned-mod v)` / `(versioned-mod eq? v)`. No empty/unset versioned
   cells — `reset!`/`swap!` and `deref-mod` never need to handle an "unset
   versioned cell" state.

## API

```clojure
(versioned-mod v)          ; :versioned? true, :eq-fn nil
(versioned-mod eq? v)      ; :versioned? true, custom comparator
(versioned? x)              ; predicate, mirrors mod?
(reset! m v)                 ; requires (versioned? m), else throws ::not-versioned.
                              ; Bypasses write-once entirely.
(swap! m f & args)            ; (reset! m (apply f (deref-mod m) args))
```

`write!` gains exactly one added guard: called on a versioned modifiable, it
throws `::write-on-versioned` ("use reset!/swap! on a versioned modifiable").
Its existing `(and written? (= write-epoch (:epoch engine)))` write-once check
is otherwise byte-for-byte unchanged and keeps firing for non-versioned cells
exactly as it does today — this guard is additive, not a modification of the
gate itself.

`mod` (plain, non-versioned) is untouched.

## Data model

One new field on the modifiable node's `:state` map: `:versioned?` (bool,
default `false`). No new engine-level fields. No separate `version-set` or
`reader-set` structures are introduced:

- The existing `:out-edges` on a cell already *is* its reader-set — that's
  what `update-cell!` walks to push dirty entries on a change.
- The existing `:dirty` priority-queue already *is* the mechanism that
  cascades a change to dependents within a pass.

Reusing both is the core simplification this design makes over the original
issue sketch (which proposed dedicated `version-set`/`reader-set` fields).

## Mechanics

`reset!` calls the existing `update-cell!` exactly as `write!` does today
(`stamp? true`): same eq-fn/`=` pruning as `write!` (a `reset!`/`swap!` to an
unchanged value enqueues nothing downstream), though the clock stamp is still
minted unconditionally on every call, exactly as it is for `write!`/`mod`/
`change!` today. Same dirty-heap push of `:out-edges` on an actual change.
`swap!` is `(reset! m (apply f (deref-mod m)
args))` — the read of the current value does **not** go through `read` (no
dependence is registered; this is an imperative peek, not a tracked read).

Two call contexts, both handled by the exact same `update-cell!` call with no
context-sensitive branching:

- **From the initial `with-incremental` body** (no `propagate!` running): the
  freshly dirtied edges sit unconsumed in the `:dirty` heap until some later
  `propagate!` call drains them — identical to how `change!` behaves today.
  Per locked decision 2, no same-pass cascade is needed or provided here.
- **From inside a reader during an active `propagate!` pass** (i.e. called
  from inside a `rerun!`-invoked reader continuation): the newly dirtied
  edges land in the *same* `:dirty` heap that `propagate-loop!` is still
  draining in its `loop`/`recur`. Cascading within the same pass is therefore
  automatic — `propagate-loop!` requires no changes.

`:write-epoch` is still set by `update-cell!` on every `reset!`/`swap!` the
same way it is on every `write!`/`mod` call (and every `change!` call, though
`change!` passes `stamp? false` — see below). This is harmless: the
only reader of `:write-epoch` is `write!`'s own write-once gate, and `write!`
is never reachable on a versioned cell (guarded, see API section) — so there
is no interaction to reason about between the two write paths.

## Errors

| Kind | Trigger |
|---|---|
| `:corevector.incremental/not-versioned` | `reset!`/`swap!` called on a non-versioned modifiable |
| `:corevector.incremental/write-on-versioned` | `write!` called on a versioned modifiable |
| `:corevector.incremental/not-modifiable` | (reused, via `as-mod`) `reset!`/`swap!` on a non-modifiable |
| `:corevector.incremental/no-engine` | (reused, via `require-engine`) no active engine |

`versioned?` never throws — like `mod?`, it is a total predicate: `(versioned? 5)` and `(versioned? nil)` both return `false` rather than raising `::not-modifiable`.

No cycle-detection error kind — see locked decision 3.

## Mechanical / naming

`(:refer-clojure :exclude [mod read])` grows to `(:refer-clojure :exclude [mod
read reset! swap!])` — `reset!`/`swap!` shadow `clojure.core`'s, same pattern
already used for `mod`/`read`.

## Testing

Extends `test/corevector/incremental_test.clj`, matching its existing
conventions (plain `deftest`s + `dbg/rerun-count` assertions, `err` helper for
checking `(:error (ex-data e))`):

- `versioned-mod` creation + `deref-mod` reads the initial value immediately.
- `reset!` called multiple times within one initial run does **not** throw
  (the escape hatch actually escapes).
- **Regression guard:** `write!` called twice on a *non-versioned* cell in
  the same epoch still throws `::write-once` — the untouched gate still
  fires exactly as before this change.
- `write!` called once on a *versioned* cell throws `::write-on-versioned`.
- `swap!` applies `f` to the cell's current value.
- Same-pass cascade: a `reset!`/`swap!` inside a reader during an active
  `propagate!` pass causes that cell's dependent reads to re-execute within
  the same pass — assert via `dbg/rerun-count`, mirroring the file's existing
  rerun-count assertions.
- No-op pruning: `reset!` to an equal value (by `=` or by a custom `eq?`)
  enqueues nothing downstream, though the clock stamp is still minted
  unconditionally, exactly as it is for `write!`/`mod` today (`change!`
  never stamps at all — it passes `stamp? false`, since it runs between
  passes, not inside one).

The file's "run incrementally, then from scratch, require the two to agree"
consistency-oracle pattern (the `linear`-style helpers) does not apply to
versioned cells — they are imperative by design, not a pure recomputation
from inputs. The new tests instead assert observable end-state + rerun-count
after a scripted `change!`/`propagate!`/`reset!`/`swap!` sequence, the same
style already used by the file's non-oracle tests (e.g.
`read-runs-eagerly-and-writes-its-destination`, `mod-predicate`).

## Documentation

README: new "Imperative versioned modifiables (opt-in)" section immediately
after "The model", clearly marked as an escape hatch so it doesn't dilute the
top-level "write-once modifiables" pitch.

## Out of scope

- Cascading during the initial (non-`propagate!`) run (locked decision 2).
- Cycle/runaway-cascade detection (locked decision 3).
- Changes to `mod`, `write!`'s core write-once check, `propagate-loop!`,
  `retire-interval!`, or any engine-level field.
