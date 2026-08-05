(ns clojure.incremental.debug
  "Introspection on a running engine — how much work propagation did, and how
   much of the graph is live.

   These are the numbers the correctness suite is written against, and they are
   useful when tuning a computation's granularity. They are *not* part of the
   stable API: they expose the engine's internal accounting, and a future
   representation may count differently. Depend on relationships between them
   (this engine's live counts equal a from-scratch engine's; the memoized
   variant churns less than the plain one), not on absolute values.

   Every function takes any modifiable of the computation, which names the
   engine, exactly as `propagate!` does."
  (:require [clojure.incremental :as inc]
            [clojure.incremental.order-maint :as om]))

(defn- engine-of [h]
  (if (inc/mod? h)
    (:engine @h)
    (throw (ex-info "expected a modifiable"
                    {:error :clojure.incremental/not-modifiable}))))

(defn rerun-count
  "Reader re-executions this engine has performed across all propagations."
  [h]
  (:rerun-count @(engine-of h)))

(defn propagate-churn
  "Reads and transient cells *recreated* during the most recent propagation. A
   memo rescue skips recreation, so this is what shows memo earning its keep."
  [h]
  (:propagate-churn @(engine-of h)))

(defn memo-hits
  "Sub-traces reused instead of recomputed."
  [h]
  (:memo-hits @(engine-of h)))

(defn live-reads
  "Read edges currently in the dependence graph."
  [h]
  (:live-reads @(engine-of h)))

(defn live-stamps
  "Stamps currently on the virtual clock, sentinel included."
  [h]
  (om/node-count (:clock @(engine-of h))))

(defn live-mods
  "Transient cells currently live — those minted inside a read or a memoized
   call. Body cells are permanent and not counted."
  [h]
  (:live-transient-mods @(engine-of h)))

(defn live-memo
  "Memo entries currently recorded across all of this engine's tables."
  [h]
  (:live-memo-entries @(engine-of h)))
