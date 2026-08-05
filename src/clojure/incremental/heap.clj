(ns clojure.incremental.heap
  "Indexed binary min-heap: `push!` / `pop-min!` / `remove-item!` are all
   O(log n), `contains-item?` and `count-` are O(1).

   Two properties the engine depends on, which a plain priority queue does not
   give:

   1. **Membership index.** Items are located by *identity*, so an item can be
      pulled out of the middle of the queue when it is retired. The native clz
      engine instead leaves retired edges in the queue and skips them on pop,
      which forces a full re-heapify whenever the virtual clock renumbers its
      tags: a retired stamp's tag is frozen at its old value while every live
      tag jumps, so retired-vs-live comparisons go stale and the heap invariant
      breaks. Removing retired items eagerly means every item in the heap has a
      live key, and renumbering is order-preserving over live keys, so the
      invariant survives renumbering with no re-heapify at all.

   2. **Identity-keyed idempotence.** Pushing an item already queued is a no-op
      rather than a duplicate entry.

   Keys are read through `key-fn` at comparison time, never cached. The heap is
   therefore valid under key mutation that preserves the relative order of the
   items it holds — exactly what the order-maintenance clock guarantees for
   linked nodes."
  (:refer-clojure :exclude [count]))

(defn make
  "A heap ordering items by `(key-fn item)`, ascending."
  [key-fn]
  (atom {:key-fn key-fn :items [] :idx {}}))

(defn- key-at [s i]
  ((:key-fn s) (nth (:items s) i)))

(defn- exchange [s i j]
  (let [items (:items s)
        a (nth items i)
        b (nth items j)]
    (assoc s
           :items (assoc items i b j a)
           :idx (assoc (:idx s) b i a j))))

(defn- sift-up [s from]
  (loop [s s i from]
    (if (zero? i)
      s
      (let [p (quot (dec i) 2)]
        (if (< (key-at s i) (key-at s p))
          (recur (exchange s i p) p)
          s)))))

(defn- sift-down [s from]
  (let [n (clojure.core/count (:items s))]
    (loop [s s i from]
      (let [l (inc (* 2 i))
            r (+ 2 (* 2 i))
            m (if (and (< l n) (< (key-at s l) (key-at s i))) l i)
            m (if (and (< r n) (< (key-at s r) (key-at s m))) r m)]
        (if (= m i)
          s
          (recur (exchange s i m) m))))))

(defn- drop-at
  "Remove the item at index `i`, restoring the heap invariant. O(log n)."
  [s i]
  (let [items (:items s)
        n (clojure.core/count items)
        gone (nth items i)
        tail (nth items (dec n))
        last? (= i (dec n))
        items' (if last? (pop items) (pop (assoc items i tail)))
        idx' (dissoc (:idx s) gone)
        idx' (if last? idx' (assoc idx' tail i))
        s' (assoc s :items items' :idx idx')]
    (if (or last? (empty? items'))
      s'
      ;; `tail` now sits at `i`: float it up if it belongs higher, then let it
      ;; settle down from wherever it landed. Exactly one of the two moves it.
      (let [s'' (sift-up s' i)]
        (sift-down s'' (get (:idx s'') tail))))))

(defn push!
  "Add `item` unless an identical item is already queued. O(log n)."
  [heap item]
  (swap! heap
         (fn [s]
           (if (contains? (:idx s) item)
             s
             (let [i (clojure.core/count (:items s))]
               (sift-up (assoc s
                               :items (conj (:items s) item)
                               :idx (assoc (:idx s) item i))
                        i)))))
  nil)

(defn pop-min!
  "Remove and return the smallest-keyed item, or nil when empty. O(log n)."
  [heap]
  (let [s @heap]
    (when (seq (:items s))
      (let [item (nth (:items s) 0)]
        (reset! heap (drop-at s 0))
        item))))

(defn remove-item!
  "Pull `item` out of the queue wherever it sits. Returns true if it was
   queued. O(log n)."
  [heap item]
  (let [s @heap]
    (if-let [i (get (:idx s) item)]
      (do (reset! heap (drop-at s i)) true)
      false)))

(defn contains-item? [heap item]
  (contains? (:idx @heap) item))

(defn count-
  "Number of queued items."
  [heap]
  (clojure.core/count (:items @heap)))
