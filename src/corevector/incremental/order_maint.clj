(ns corevector.incremental.order-maint
  "The virtual clock: a Bender-2002 single-level order-maintenance structure.

   A doubly-linked list whose nodes carry an integer `tag` that totally orders
   them, so `before?` is an O(1) integer compare while inserts stay O(1)
   amortized. Self-adjusting computation hammers one region of the clock — it
   repeatedly inserts a stamp immediately after the current time — which
   exhausts plain integer gaps and would force O(n) renumbering per insert. The
   Bender rule fixes that: relabel the smallest enclosing range that is not
   overflowing. On insert we walk outward over aligned dyadic ranges of size
   2^i around the insertion point, stop at the smallest one whose density is
   at most T^-i (T = 3/2), and redistribute that range's tags evenly. When the
   live count leaves [n-ref/2, 2*n-ref] the whole structure is re-spaced
   instead. Both amortize to O(1).

   Tags live in [1, 2^52) rather than the native engine's full u64 universe.
   Two host limits set that ceiling: clz turns integer overflow into an
   uncatchable panic, and clz's `<` / `>` compare integers by converting to
   double, so above 2^53 they silently report two distinct tags as neither
   less nor greater. Staying under 2^52 keeps every comparison exact on all
   three runtimes and leaves the arithmetic clear of the sign bit. The
   capacity cost is nil in practice — at T = 3/2 a 32-bit universe already
   holds ~430k stamps, so 52 bits is astronomically more than any SAC trace.

   Both relabel and rebuild rewrite tags in list order, so they never change
   the relative order of linked nodes. Anything keyed on `tag` (the engine's
   dirty queue) therefore stays valid across them, provided it only holds
   nodes that are still linked. Unlinked nodes keep their frozen tags and must
   not be compared against live ones.

   Nodes are atoms holding a plain map. Atoms compare and hash by identity on
   every target runtime, which is what makes a node usable as a map key and
   what stops `=` from recursing through the list's cyclic prev/next links.")

;; Tag universe. MAX-TAG is 2^52 — see the exactness note in the ns docstring.
;; The relabel walk's `lo + size` never leaves it.
(def ^:private MAX-TAG 4503599627370496)
(def ^:private MAX-SHIFT 50)

;; Density base T = 3/2 as an exact rational: the test `cnt/2^i <= T^-i` is
;; equivalent to `cnt <= (4/3)^i`, i.e. `cnt <= 4^i / 3^i`, which needs no
;; floating point and no large products. `pow4` grows fast, so once it passes
;; GROWTH-CEILING the test is trivially satisfied and we stop tracking it.
(def ^:private GROWTH-CEILING 1073741824)                  ; 2^30

(def ^{:dynamic true
       :doc "Test hook: when true, every insert and relink takes the
             whole-structure rebuild branch instead of the local one. Rebuilds
             are what renumber every live tag at once, so this is how a test
             exercises the renumbering path deterministically instead of
             waiting for the growth threshold to trip. Never bind it in
             production — it makes every insert O(n)."}
  *force-rebuild*
  false)

(defn make-node
  "A detached node. The engine fills in the owner."
  [tag]
  (atom {:tag tag :prev nil :next nil :owner nil :dead false}))

(defn tag [node] (:tag @node))
(defn node-next [node] (:next @node))
(defn dead? [node] (:dead @node))

(defn owner
  "Whatever the engine hung on this stamp — the read it starts, the transient
   cell born at it, or the memo entry it ends. A stamp has at most one owner:
   each of those mints its own stamp."
  [node]
  (:owner @node))

(defn set-owner! [node v] (swap! node assoc :owner v) nil)

(defn before?
  "Does `a` come strictly before `b`? O(1). Meaningful only for nodes that are
   both linked — an unlinked node's tag is frozen at its old value."
  [a b]
  (< (tag a) (tag b)))

(defn make
  "A clock holding a single sentinel node, which is also the initial current
   time. The list is never empty."
  []
  (let [sentinel (make-node (quot MAX-TAG 2))]
    (atom {:head sentinel :tail sentinel :current sentinel
           :count 1 :n-ref 1
           :relabel-count 0 :rebuild-count 0})))

(defn head [clock] (:head @clock))
(defn current [clock] (:current @clock))
(defn node-count [clock] (:count @clock))
(defn relabel-count [clock] (:relabel-count @clock))
(defn rebuild-count [clock] (:rebuild-count @clock))

(defn set-current!
  "Rewind (or advance) the insertion point. The engine does this before
   re-running a read, so the regenerated stamps land where the old ones were."
  [clock node]
  (swap! clock assoc :current node)
  nil)

;; ── tag assignment ───────────────────────────────────────────────────────────

(defn- rebuild!
  "Re-space every live tag evenly across the universe and reset the rebuild
   reference size. Touches tags only, never structure, so `current` and every
   node identity survive. O(n)."
  [clock]
  (let [n (:count @clock)
        step (quot (dec MAX-TAG) (inc n))]
    (loop [node (:head @clock) t step]
      (when node
        (swap! node assoc :tag t)
        (recur (:next @node) (+ t step))))
    (swap! clock (fn [s] (-> s
                             (assoc :n-ref n)
                             (update :rebuild-count inc))))
    nil))

(defn- redistribute!
  "Evenly space the contiguous run `first-node..last-node` (which holds `cnt`
   nodes) inside [lo, hi), keeping tags strictly increasing and clear of the
   neighbours outside the range."
  [first-node last-node lo hi cnt]
  (let [step (quot (- hi lo) (inc cnt))]
    (loop [node first-node t (+ lo step)]
      (when node
        (swap! node assoc :tag t)
        (when-not (identical? node last-node)
          (recur (:next @node) (+ t step)))))
    nil))

(defn- run-bounds
  "The contiguous run of linked nodes whose tags fall in [lo, hi), as seen from
   `node` (whose own tag is not yet meaningful on the insert path)."
  [node lo hi]
  (let [first-node (loop [n node]
                     (let [p (:prev @n)]
                       (if (and p (>= (:tag @p) lo)) (recur p) n)))
        last-node (loop [n node]
                    (let [nx (:next @n)]
                      (if (and nx (< (:tag @nx) hi)) (recur nx) n)))]
    [first-node last-node]))

(defn- run-length [first-node last-node]
  (loop [n first-node c 0]
    (let [c (inc c)]
      (if (identical? n last-node)
        c
        (recur (:next @n) c)))))

(defn- relabel-enclosing!
  "Bender's relabel: walk outward over aligned dyadic ranges of size 2^i
   containing the insertion point (pivot = the predecessor's tag) and stop at
   the smallest one that has both capacity (size > cnt) and density at most
   T^-i. Aligned dyadic ranges nest and partition cleanly, so the nodes inside
   one are exactly a contiguous sublist and everything outside keeps a tag
   below lo or at/above hi — global order is preserved for free.

   Falls back to a whole-structure rebuild when the range has grown to cover
   the entire list and still overflows."
  [clock node pivot]
  (loop [i 1 pow3 3 pow4 4]
    (let [size (bit-shift-left 1 i)
          lo (- pivot (mod pivot size))
          hi (min MAX-TAG (+ lo size))
          [first-node last-node] (run-bounds node lo hi)
          cnt (run-length first-node last-node)
          ;; cnt/2^i <= (2/3)^i  <=>  cnt <= 4^i / 3^i
          sparse? (or (nil? pow4) (<= cnt (quot pow4 pow3)))]
      (cond
        (and (> size cnt) sparse?)
        (do (redistribute! first-node last-node lo hi cnt)
            (swap! clock update :relabel-count inc)
            nil)

        (or (and (identical? first-node (:head @clock))
                 (identical? last-node (:tail @clock)))
            (>= i MAX-SHIFT))
        (rebuild! clock)

        :else
        (let [pow4' (when (and pow4 (< pow4 GROWTH-CEILING)) (* pow4 4))]
          (recur (inc i) (if pow4' (* pow3 3) pow3) pow4'))))))

(defn- assign-tag!
  "Give the freshly linked `node` a tag between its neighbours, relabelling
   first when the gap is exhausted."
  [clock node]
  (let [lo (:tag @(:prev @node))
        nxt (:next @node)
        hi (if nxt (:tag @nxt) MAX-TAG)]
    (if (> hi (inc lo))
      (swap! node assoc :tag (+ lo (quot (- hi lo) 2)))
      ;; No room. The relabel re-tags the whole enclosing run, `node` included,
      ;; so there is no separate midpoint step afterwards. Pivot on the
      ;; predecessor's tag: the lower edge of the exhausted gap.
      (relabel-enclosing! clock node lo))
    nil))

(defn- link-after-current!
  "Splice `node` in after current and take the tag/rebuild path. Shared by
   fresh inserts and rescue relinks — a relink differs only in that the node
   already exists and keeps its back-pointers."
  [clock node]
  (let [cur (current clock)
        after (:next @cur)]
    (swap! node assoc :prev cur :next after :dead false)
    (swap! cur assoc :next node)
    (if after
      (swap! after assoc :prev node)
      (swap! clock assoc :tail node))
    (swap! clock update :count inc)
    (let [{:keys [count n-ref]} @clock]
      (if (or *force-rebuild* (> count (* 2 n-ref)) (< (* 2 count) n-ref))
        (rebuild! clock)
        (assign-tag! clock node)))
    (swap! clock assoc :current node)
    node))

(defn insert-after-current!
  "Mint a stamp immediately after current, advance current to it, return it.
   O(1) amortized."
  [clock]
  (link-after-current! clock (make-node 0)))

(defn relink-after-current!
  "Put an already-unlinked `node` back into the list after current, preserving
   its identity and every back-pointer, and clear its dead flag. This is the
   memo rescue path. O(1) amortized."
  [clock node]
  (link-after-current! clock node)
  nil)

(defn unlink!
  "Remove `node` from the list and mark it dead, leaving its own prev/next
   pointers intact so a later rescue walk can still follow the original chain.
   `current` falls back to the predecessor, then the successor, then head.
   Must not be called on the sole sentinel. O(1)."
  [clock node]
  (let [{:keys [prev next]} @node]
    (when prev (swap! prev assoc :next next))
    (when next (swap! next assoc :prev prev))
    (swap! clock
           (fn [s]
             (cond-> s
               (identical? (:head s) node) (assoc :head next)
               (identical? (:tail s) node) (assoc :tail prev)
               (identical? (:current s) node) (assoc :current (or prev next (:head s)))
               true (update :count dec))))
    (swap! node assoc :dead true))
  nil)
