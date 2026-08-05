(ns corevector.incremental.order-maint-test
  (:require [corevector.incremental.order-maint :as om]
            [corevector.incremental.rng :as rng]
            [clojure.test :refer [deftest is testing]]))

(defn- nodes
  "Every live node, head to tail."
  [clock]
  (loop [n (om/head clock) acc []]
    (if n
      (recur (om/node-next n) (conj acc n))
      acc)))

(defn- tags [clock] (mapv om/tag (nodes clock)))

(defn- ordered?
  "Tag order agrees with list order, strictly. Written as an explicit loop:
   clz's `every?` recurses per element and blows the stack a few hundred items
   in, and these clocks run to thousands of stamps."
  [clock]
  (let [ts (tags clock)
        n (count ts)]
    (loop [i 1]
      (cond
        (>= i n) true
        (< (nth ts (dec i)) (nth ts i)) (recur (inc i))
        :else false))))

(defn- check-invariants [clock label]
  (is (ordered? clock) (str label ": tags monotone along the list"))
  (is (= (count (nodes clock)) (om/node-count clock))
      (str label ": count tracks live nodes")))

(deftest fresh-clock-holds-only-the-sentinel
  (let [clock (om/make)]
    (is (= 1 (om/node-count clock)))
    (is (identical? (om/head clock) (om/current clock)))
    (is (nil? (om/node-next (om/head clock))))))

(deftest insert-after-current-advances-current
  (let [clock (om/make)
        a (om/insert-after-current! clock)
        b (om/insert-after-current! clock)]
    (is (identical? b (om/current clock)))
    (is (= [(om/head clock) a b] (nodes clock)))
    (is (om/before? a b))
    (is (not (om/before? b a)))
    (check-invariants clock "two inserts")))

(deftest insert-splices-between-neighbours
  (testing "resetting current makes the next insert land in the middle"
    (let [clock (om/make)
          a (om/insert-after-current! clock)
          b (om/insert-after-current! clock)
          _ (om/set-current! clock a)
          mid (om/insert-after-current! clock)]
      (is (= [(om/head clock) a mid b] (nodes clock)))
      (is (om/before? a mid))
      (is (om/before? mid b))
      (check-invariants clock "middle insert"))))

(deftest hammering-one-spot-stays-ordered
  (testing "the SAC access pattern: repeatedly insert right after the same node"
    (let [clock (om/make)
          anchor (om/insert-after-current! clock)]
      (dotimes [_ 500]
        (om/set-current! clock anchor)
        (om/insert-after-current! clock))
      (check-invariants clock "hammer")
      (is (= 502 (om/node-count clock)))
      (is (pos? (+ (om/relabel-count clock) (om/rebuild-count clock)))
          "the relabel/rebuild path must actually fire"))))

(deftest appending-grows-and-rebuilds
  (let [clock (om/make)]
    (dotimes [_ 2000] (om/insert-after-current! clock))
    (check-invariants clock "append 2000")
    (is (pos? (om/rebuild-count clock)))))

(deftest unlink-preserves-the-frozen-successor-chain
  (testing "an unlinked node keeps its own next pointer so a rescue walk can follow it"
    (let [clock (om/make)
          a (om/insert-after-current! clock)
          b (om/insert-after-current! clock)
          c (om/insert-after-current! clock)]
      (om/unlink! clock b)
      (is (= [(om/head clock) a c] (nodes clock)))
      (is (= 3 (om/node-count clock)))
      (is (identical? c (om/node-next b)) "b still points at its old successor")
      (is (om/dead? b))
      (check-invariants clock "after unlink"))))

(deftest unlink-moves-current-off-the-removed-node
  (let [clock (om/make)
        a (om/insert-after-current! clock)
        b (om/insert-after-current! clock)]
    (is (identical? b (om/current clock)))
    (om/unlink! clock b)
    (is (identical? a (om/current clock)))))

(deftest relink-reinserts-and-clears-dead
  (let [clock (om/make)
        a (om/insert-after-current! clock)
        b (om/insert-after-current! clock)
        c (om/insert-after-current! clock)]
    (om/unlink! clock b)
    (om/set-current! clock c)
    (om/relink-after-current! clock b)
    (is (= [(om/head clock) a c b] (nodes clock)))
    (is (not (om/dead? b)))
    (is (= 4 (om/node-count clock)))
    (is (om/before? c b))
    (check-invariants clock "after relink")))

(deftest relink-preserves-identity-and-back-pointers
  (let [clock (om/make)
        a (om/insert-after-current! clock)]
    (om/set-owner! a :the-edge)
    (om/unlink! clock a)
    (om/relink-after-current! clock a)
    (is (= :the-edge (om/owner a)))))

(deftest randomized-insert-unlink-keeps-order
  (doseq [seed (range 25)]
    (let [r (rng/make seed)
          clock (om/make)
          live (atom [])]
      (dotimes [_ 300]
        (let [ns @live]
          (if (or (empty? ns) (< (rng/next-int r 3) 2))
            (do (when (seq ns) (om/set-current! clock (rng/pick r ns)))
                (swap! live conj (om/insert-after-current! clock)))
            (let [victim (rng/pick r ns)]
              (om/unlink! clock victim)
              (swap! live (fn [v] (vec (remove #(identical? % victim) v))))))))
      (check-invariants clock (str "seed " seed)))))

(deftest before-is-a-total-order-over-live-nodes
  (doseq [seed (range 10)]
    (let [r (rng/make seed)
          clock (om/make)
          made (atom [])]
      (dotimes [_ 120]
        (let [ns @made]
          (when (seq ns) (om/set-current! clock (rng/pick r ns)))
          (swap! made conj (om/insert-after-current! clock))))
      ;; list position is the ground truth `before?` must agree with
      (let [ordered (nodes clock)
            pos (into {} (map-indexed (fn [i n] [n i]) ordered))]
        (dotimes [_ 200]
          (let [x (rng/pick r ordered)
                y (rng/pick r ordered)]
            (when-not (identical? x y)
              (is (= (< (get pos x) (get pos y)) (om/before? x y))
                  (str "seed " seed)))))))))
