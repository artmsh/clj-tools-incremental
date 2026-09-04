(ns corevector.incremental.specs.alpha
  "Optional clojure.spec.alpha (spec1 — NOT `clojure.alpha.spec`/spec2, which is
   git-dep-only and never released to Maven Central) definitions for
   corevector.incremental.

   JVM Clojure ONLY. clz has no clojure.spec.alpha at all and stock Babashka
   does not bundle it, so this file lives outside `:paths` (it is loaded via the
   `.spec` extra-path alias), is never required by corevector.incremental
   itself, and never appears on script/test-all.sh's command lines. Loading it
   has zero effect on the library's three-runtime portability.

   OPT-IN, WITH ONE EXCEPTION: the `s/fdef`s below are inert until you call
   (clojure.spec.test.alpha/instrument) yourself. The exception is the fdef on
   the `with-incremental` MACRO — the compiler checks a macro's :args spec at
   every macroexpansion, with no instrument call, from the moment this ns is
   loaded. That is the documented behaviour of specced macros (the same
   mechanism by which clojure.core.specs.alpha checks `defn`/`let` syntax), and
   the reason the macro spec below is deliberately no stricter than the
   docstring: an over-tight macro spec would break compilation of every
   downstream call site.

   THE IDENTITY TRAP: a modifiable is an atom-backed node in a graph full of
   reference cycles (cell -> out-edge -> :src cell, cell -> engine -> clock ->
   stamp owner -> cell). Any spec that tried to describe a cell STRUCTURALLY —
   `s/keys`, `map-of`, anything that walks or prints it — would recurse
   forever; `pr-str` of a live cell overflows the stack, which means an
   instrumentation failure on an arg list that CONTAINS a valid cell is itself
   unprintable. Every spec here therefore identifies nodes by PREDICATE
   (`mod?`, a node-kind keyword lookup) and never by shape.

   ERROR KEY: this library's ex-data key is `:error` (see `fail` in
   corevector.incremental), NOT `:type` as in the sibling corevector.anthropic
   library. Do not copy that name across.

   NOTE: unlike `defn`/`def`, `s/def` and `s/fdef` are 2-arg macros (key,
   spec-form) with no docstring slot — the explanatory comments below sit ABOVE
   each form rather than inside it. Keywords are written `::inc/x`, which the
   `inc` alias resolves to `:corevector.incremental/x`: data specs register
   under the SOURCE namespace, so callers find them where they expect."
  (:require [clojure.spec.alpha :as s]
            [corevector.incremental :as inc]))

;; ── nodes ────────────────────────────────────────────────────────────────────

;; The only sound way to spec a modifiable: its own total type test. `mod?`
;; reads the kind off the outer map without dereferencing the atom, so it
;; neither forces a `delay`, blocks on a `promise`, nor touches the cyclic
;; graph underneath. See the ns docstring on why nothing structural is safe.
(s/def ::inc/modifiable inc/mod?)

;; The engine node `engine-of` returns. Same identity-not-shape rule: a keyword
;; lookup on the outer map, no deref. `:corevector.incremental/type` is the
;; library's private node-kind key, written out literally here; it is NOT
;; registered as a spec, deliberately — registering a spec under that keyword
;; would make it look like a validatable field of every node map.
(s/def ::inc/engine
  (fn [x] (and (map? x) (= :engine (get x :corevector.incremental/type)))))

;; ── callables ────────────────────────────────────────────────────────────────

;; A cell's conservative comparator, invoked as `(eq? old new)` and coerced with
;; `boolean`. `ifn?` — not `fn?` — is the exact "is callable" test: `fn?` is
;; strictly narrower and would wrongly reject a multimethod, which is a
;; perfectly legal comparator here. Spec cannot express "callable with exactly
;; 2 args" without `s/fspec`, and `s/fspec` conformance generates arguments,
;; which needs org.clojure/test.check — absent from this project's deps.
(s/def ::inc/eq-fn ifn?)

;; A `read` continuation, invoked as `(k v)` — or `(k v1 .. vN)` when the read
;; names N modifiables; its return value is discarded. `ifn?` alone is not
;; enough here: a modifiable is a map, and maps are `ifn?`, so `ifn?` would
;; conform the swapped legacy call `(read m k)` at the `:k` position and then
;; report the failure against the SECOND argument. Excluding modifiables makes
;; the arity-order mistake fail where it is made, matching the runtime's
;; `::inc/not-continuation` guard.
(s/def ::inc/continuation (s/and ifn? (complement inc/mod?)))

;; The thunk `call-with-incremental` runs, invoked as `(thunk)`.
(s/def ::inc/thunk ifn?)

;; The function `memo` wraps, invoked as `(apply f args)`.
(s/def ::inc/memoizable ifn?)

;; ── errors ───────────────────────────────────────────────────────────────────

;; Every `:error` identity corevector.incremental itself can throw — see `fail`
;; and the README's error list. A closed set on purpose: an `:error` this
;; library did not document throwing is exactly the case worth catching in a
;; spec, not silently accepting as "some keyword or other".
;;
;; The first eight are misuse. `/interval-invariant` is different in kind: it
;; reports an internal-consistency failure of the engine, i.e. a bug in the
;; library, and is unreachable by any documented misuse — it is in the set
;; because it is a value this library can genuinely put in an ex-data, not
;; because a caller can provoke it.
(s/def ::inc/error-id
  #{:corevector.incremental/no-engine
    :corevector.incremental/not-modifiable
    :corevector.incremental/not-continuation
    :corevector.incremental/unset-mod
    :corevector.incremental/write-once
    :corevector.incremental/engine-in-use
    :corevector.incremental/not-versioned
    :corevector.incremental/write-on-versioned
    :corevector.incremental/interval-invariant})

(s/def ::inc/error ::inc/error-id)

;; Shape of every ex-info this library throws: (s/valid? ::inc/ex-data (ex-data e)).
;; `fail` builds exactly `{:error kind}` — one required key, no optional ones.
;; Match on `(:error (ex-data e))`, never on the message.
(s/def ::inc/ex-data (s/keys :req-un [::inc/error]))

;; ── functions ────────────────────────────────────────────────────────────────
;;
;; Fully-qualified symbols throughout: this namespace defines `mod` and `read`,
;; so an unqualified `(s/fdef mod ...)` would silently spec `clojure.core/mod`.
;;
;; Every fdef whose first parameter is a cell specs it as ::inc/modifiable, not
;; `any?`. That does mean instrumenting turns the library's own documented
;; `:corevector.incremental/not-modifiable` ex-info into a spec failure for
;; calls like `(deref-mod 5)` — instrument intercepts before the function body's
;; `as-mod` ever runs. Accepting every valid shape and rejecting invalid ones is
;; the point of the spec; the library's runtime error path is unchanged when
;; instrument is off, which is the default.

(s/fdef corevector.incremental/mod?
  :args (s/cat :x any?)
  :ret boolean?)

;; The three arities are distinguished by argument COUNT alone, so the branches
;; cannot alias even when the 1-arity value is itself a function: a top-level
;; regex spec must consume all of its input.
(s/fdef corevector.incremental/mod
  :args (s/alt :unwritten (s/cat)
               :value     (s/cat :v any?)
               :eq+value  (s/cat :eq? ::inc/eq-fn :v any?))
  :ret ::inc/modifiable)

;; Unlike `mod`, there is no 0-arity: a versioned cell is never unset.
(s/fdef corevector.incremental/versioned-mod
  :args (s/alt :value    (s/cat :v any?)
               :eq+value (s/cat :eq? ::inc/eq-fn :v any?))
  :ret ::inc/modifiable)

(s/fdef corevector.incremental/versioned?
  :args (s/cat :x any?)
  :ret boolean?)

;; `:ret any?` is the honest contract, not a dodge: cells are value-agnostic and
;; `(mod nil)` is a legal written cell, so nil is a legal result too. Reading an
;; unwritten cell throws :unset-mod rather than returning a distinguishable
;; sentinel, which is why there is no nilable-or-not question to answer here.
(s/fdef corevector.incremental/deref-mod
  :args (s/cat :m ::inc/modifiable)
  :ret any?)

(s/fdef corevector.incremental/write!
  :args (s/cat :m ::inc/modifiable :v any?)
  :ret nil?)

(s/fdef corevector.incremental/reset!
  :args (s/cat :m ::inc/modifiable :v any?)
  :ret nil?)

(s/fdef corevector.incremental/swap!
  :args (s/cat :m ::inc/modifiable :f ifn? :args (s/* any?))
  :ret nil?)

(s/fdef corevector.incremental/change!
  :args (s/cat :m ::inc/modifiable :v any?)
  :ret nil?)

;; `:ret nil?` is doubly documented — the README API table ("Returns nil") and
;; the docstring ("Returns nil — a modifiable's contents leave only through a
;; write!"). It is a contract, not an implementation artifact: a `read` that
;; returned its continuation's value would be an escape hatch around `write!`
;; and would silently end incrementality.
(s/fdef corevector.incremental/read
  :args (s/cat :k ::inc/continuation
               :m ::inc/modifiable
               :ms (s/* ::inc/modifiable))
  :ret nil?)

(s/fdef corevector.incremental/propagate!
  :args (s/cat :h ::inc/modifiable)
  :ret nil?)

;; `:ret fn?` (not `ifn?`): `memo` returns a literal `(fn [& args] ...)`, so the
;; narrower predicate is entailed here rather than assumed — the reverse of the
;; ::inc/eq-fn argument above, where the caller supplies the value.
(s/fdef corevector.incremental/memo
  :args (s/cat :f ::inc/memoizable)
  :ret fn?)

;; Documented "Internal; corevector.incremental.debug is the only intended
;; caller", but public, hence specced.
(s/fdef corevector.incremental/engine-of
  :args (s/cat :h ::inc/modifiable)
  :ret ::inc/engine)

(s/fdef corevector.incremental/call-with-incremental
  :args (s/cat :thunk ::inc/thunk)
  :ret any?)

;; MACRO SYNTAX SPEC — modelled on how clojure.core.specs.alpha specs `let`:
;; `:args` only, no `:ret` (a macro's return value is a form, and spec does not
;; check :ret at macroexpansion anyway). Checked by the compiler automatically
;; once this ns is loaded — see the ns docstring.
;;
;; `vector?` is the docstring's own word for the first argument ("The binding
;; vector is accepted for symmetry with the native clz macro and is ignored"),
;; and it accepts 100% of the documented corpus: every call site in the README,
;; the tests and the docstrings passes `[]`.
(s/fdef corevector.incremental/with-incremental
  :args (s/cat :bindings vector? :body (s/* any?)))
