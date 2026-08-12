(ns corevector.incremental.debug.specs.alpha
  "Optional clojure.spec.alpha definitions for corevector.incremental.debug.

   READ THIS FIRST: corevector.incremental.debug is explicitly NOT stable API.
   Its own ns docstring says so — it exposes the engine's internal accounting
   and 'a future representation may count differently'. These specs describe
   what the accessors return today; they are not a promise that the numbers
   keep meaning the same thing. The library's own advice stands: depend on
   RELATIONSHIPS between these numbers (an edited engine's live counts equal a
   fresh one's; the memoized variant churns less than the plain one), never on
   absolute values — and a spec cannot express a relationship between two
   separate calls at all.

   JVM Clojure only; opt-in; see corevector.incremental.specs.alpha's ns
   docstring for the runtime and identity-trap notes that apply here too.

   Every accessor takes any modifiable of the computation, which names the
   engine, exactly as `propagate!` does — hence the shared ::inc/modifiable."
  (:require [clojure.spec.alpha :as s]
            [corevector.incremental :as inc]
            [corevector.incremental.debug :as debug]
            [corevector.incremental.specs.alpha]))

;; ── monotone counters ────────────────────────────────────────────────────────
;;
;; `nat-int?` is entailed, not assumed, for these three: each is initialised to
;; 0 and only ever `inc`'d (:rerun-count and :memo-hits over the engine's whole
;; life, :propagate-churn reset to 0 at the top of each `propagate!`).

(s/fdef corevector.incremental.debug/rerun-count
  :args (s/cat :h ::inc/modifiable)
  :ret nat-int?)

(s/fdef corevector.incremental.debug/propagate-churn
  :args (s/cat :h ::inc/modifiable)
  :ret nat-int?)

(s/fdef corevector.incremental.debug/memo-hits
  :args (s/cat :h ::inc/modifiable)
  :ret nat-int?)

;; ── clock size ───────────────────────────────────────────────────────────────
;;
;; `pos-int?`, not `nat-int?`: the clock is created holding one sentinel node
;; (:count 1) and `unlink!` is documented as never being called on the sole
;; sentinel, so the count cannot reach 0. The docstring's own "sentinel
;; included" says the same thing.

(s/fdef corevector.incremental.debug/live-stamps
  :args (s/cat :h ::inc/modifiable)
  :ret pos-int?)

;; ── liveness counts — :args only, :ret deliberately UNSPECCED ────────────────
;;
;; These three are inc'd on creation and dec'd in `reclaim!`, once per entry
;; still flagged in :pending-dead-*. Unlike the monotone counters above, their
;; non-negativity is a claim about the retire/rescue bookkeeping rather than
;; something the code makes evident: an item retired, rescued by a memo hit,
;; and retired again inside one pass is conj'd onto its :pending-dead-* vector
;; twice while having been counted once, and `reclaim!` would then decrement
;; twice. The test suite's space-integrity oracles say this does not happen in
;; the exercised scenarios, which is evidence, not a proof.
;;
;; Rather than guess between `nat-int?` (assumes the bookkeeping is airtight)
;; and `int?` (concedes it may not be), the :ret is omitted — which spec
;; records as `:ret any?`, i.e. no claim (verified: (s/describe (:ret (s/get-spec
;; `live-reads))) => any?). That is a deliberately open question, not a widening
;; to dodge one: the choice is escalated rather than silently made, and :args
;; instrumentation is unaffected either way.

(s/fdef corevector.incremental.debug/live-reads
  :args (s/cat :h ::inc/modifiable))

(s/fdef corevector.incremental.debug/live-mods
  :args (s/cat :h ::inc/modifiable))

(s/fdef corevector.incremental.debug/live-memo
  :args (s/cat :h ::inc/modifiable))
