# Issue #16 audit follow-up

Follow-up to the 2026-09-20 audit (clj-tools-incremental#16),
verified on 2026-10-03 against `main` at
`67e2d8b023a39833fe675d2625dbd751bf8e2b1e` and the cleanup diff.

## Scope and decisions

The author selected: **finish audit follow-ups; keep #14 and #15 open**.
Closing the audit report does not implement or close the separate feature tickets.

- #15: formula cells (clj-tools-incremental#15) remains
  open and unscheduled. When a consumer is named, start with
  `docs/superpowers/specs/formula-design.md`, then a plan whose first test checks
  the three-layer per-cell `rerun-count` relationship.
- #14: reactive signals and streams (clj-tools-incremental#14)
  remains open and unscheduled, after #15. Its first artifact remains
  `docs/superpowers/specs/reactive-design.md`; settle placement and O(Δ) before
  implementing a surface. SAC's minimal re-execution does not supply Z-set delta
  maintenance. The existing `corevector-relational` algebra remains the candidate
  for that requirement.
- Preserve the two-surface naming decision: `corevector.formula` for cells,
  `corevector.reactive` for streams; reserve `corevector.dataflow` as a possible
  umbrella alias. There is no new engine dependency blocker.

The design documents, feature acceptance tests, rolling-window measurements,
and backpressure investigation belong to those feature tickets. They are not
claimed complete by closing this audit.

## Completed repository follow-ups

- Updated the README's clz link and the versioned-modifiables design's tracker
  link to `https://forge.example/`.
- Documented that `.spec/` is outside the default classpath and JVM-only. Added
  an opt-in `:spec` alias so the existing spec namespaces can actually be loaded
  using the documented command. Function instrumentation remains explicit;
  loading the macro spec enables compiler argument checks.
- Ignored the five local scaffolding paths identified by the audit: `.agents/`,
  `.claude/`, `.omc/`, `docs/rpers/`, and `skills-lock.json`. The ignore patterns
  are rooted; the files were preserved, and tracked `.rpers/` configuration
  remains tracked.
- Removed the unsupported claim of a roughly 75-frame clz ceiling. Verified a
  400-input `read` on JVM Clojure, Babashka, and clz, including propagation after
  editing the first input. The README retains the recommendation to balance
  wide computations and avoid unbounded read arity.

## Cross-repository follow-up

There is no `clz.edn` in this repository. The manifest named by the original
audit belongs to `art/clz`.

Rechecked `art/clz` at `79b0362aba216213b5d2d0e65ec0b2b576b11e46`:

- Its manifest still pins the three engine namespaces to `ab44191`, before
  the continuation-first API change, using `forge.example` URLs.
- `src/clz/parsing/derivative_incremental.clj` has since been removed. The
  surviving `test/incremental_surface_test.clj` still uses the old read order.
- The old pin and callers remain mutually compatible. A pin-only upgrade would
  break the callers; this is not a present regression in this library.
- Checked all 44 open clz issues; no existing ticket covered this maintenance.
  Filed art/clz#588 (clz#588) with coordinated pin,
  caller, URL/TLS, and regression-test acceptance criteria.

Historical Brain notes are external session records, not distributed library
files; this cleanup updates repository documentation and tracks the external
manifest work in the owning repository.

## Verification

- `./script/test-all.sh`: each runtime ran **70 tests / 3,871 assertions** with
  **0 failures / 0 errors**; the combined script reported `all runtimes green`.
  Verified before and after the cleanup. This resolves the original audit's
  missing full three-runtime verification.
- The README's `clojure -M:spec -e` command successfully loaded both optional
  namespaces.
- A temporary 400-input probe computed `79800`, edited the first input from
  `0` to `1`, propagated, and computed `79801` on all three runtimes.
- `git check-ignore` matched all five scaffolding paths, and `git diff --check`
  passed. No engine source or default runtime paths were changed.

No high-rate stream timing/memory profile or relational-suite run is claimed.
Those original verification limits remain relevant to #14's future design.
