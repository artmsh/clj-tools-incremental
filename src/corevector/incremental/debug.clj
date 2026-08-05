(ns corevector.incremental.debug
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
  (:require [corevector.incremental :as inc]
            [corevector.incremental.order-maint :as om]))

(defn- stat [h k]
  (k @(:state (inc/engine-of h))))

(defn rerun-count
  "Reader re-executions this engine has performed across all propagations."
  [h]
  (stat h :rerun-count))

(defn propagate-churn
  "Reads and transient cells *recreated* during the most recent propagation. A
   memo rescue skips recreation, so this is what shows memo earning its keep."
  [h]
  (stat h :propagate-churn))

(defn memo-hits
  "Sub-traces reused instead of recomputed, over this engine's whole life."
  [h]
  (stat h :memo-hits))

(defn live-reads
  "Read edges currently in the dependence graph."
  [h]
  (stat h :live-reads))

(defn live-stamps
  "Stamps currently on the virtual clock, sentinel included."
  [h]
  (om/node-count (stat h :clock)))

(defn live-mods
  "Transient cells currently live — those minted inside a read or a memoized
   call. Body cells are permanent and not counted."
  [h]
  (stat h :live-transient-mods))

(defn live-memo
  "Memo entries currently recorded across all of this engine's tables."
  [h]
  (stat h :live-memo-entries))
