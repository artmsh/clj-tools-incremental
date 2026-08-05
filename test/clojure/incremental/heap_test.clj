(ns clojure.incremental.heap-test
  (:require [clojure.incremental.heap :as h]
            [clojure.incremental.rng :as rng]
            [clojure.test :refer [deftest is testing]]))

;; Items are boxes (atoms) so identity, not value, is what the index keys on —
;; the engine pushes read-edges that may compare equal by content.
(defn- box [k] (atom {:k k}))
(defn- kf [b] (:k @b))

(defn- shuffle-with
  "Deterministic Fisher-Yates using `r` — `shuffle` is unseeded."
  [r v]
  (loop [items (vec v) i (dec (count v)) acc []]
    (if (neg? i)
      acc
      (let [j (rng/next-int r (inc i))
            x (nth items j)
            items (assoc items j (nth items i))]
        (recur (assoc items i x) (dec i) (conj acc x))))))

(defn- drain [heap]
  (loop [acc []]
    (if-let [x (h/pop-min! heap)]
      (recur (conj acc x))
      acc)))

(deftest empty-heap
  (let [heap (h/make kf)]
    (is (zero? (h/count- heap)))
    (is (nil? (h/pop-min! heap)))))

(deftest pops-in-key-order
  (let [heap (h/make kf)
        boxes (mapv box [5 1 9 3 7 2])]
    (doseq [b boxes] (h/push! heap b))
    (is (= 6 (h/count- heap)))
    (is (= [1 2 3 5 7 9] (mapv kf (drain heap))))
    (is (zero? (h/count- heap)))))

(deftest push-is-idempotent-per-identity
  (testing "same item pushed twice occupies one slot"
    (let [heap (h/make kf)
          b (box 4)]
      (h/push! heap b)
      (h/push! heap b)
      (is (= 1 (h/count- heap)))
      (is (identical? b (h/pop-min! heap)))
      (is (nil? (h/pop-min! heap)))))
  (testing "equal-by-value but distinct items both fit"
    (let [heap (h/make kf)
          x (box 4)
          y (box 4)]
      (is (= @x @y))
      (h/push! heap x)
      (h/push! heap y)
      (is (= 2 (h/count- heap))))))

(deftest contains-tracks-membership
  (let [heap (h/make kf)
        b (box 1)]
    (is (not (h/contains-item? heap b)))
    (h/push! heap b)
    (is (h/contains-item? heap b))
    (h/pop-min! heap)
    (is (not (h/contains-item? heap b)))))

(deftest remove-by-identity
  (let [heap (h/make kf)
        boxes (mapv box [5 1 9 3 7 2])]
    (doseq [b boxes] (h/push! heap b))
    (is (true? (h/remove-item! heap (nth boxes 2))))          ; key 9
    (is (true? (h/remove-item! heap (nth boxes 1))))          ; key 1, the min
    (is (false? (h/remove-item! heap (box 42))))              ; absent
    (is (= [2 3 5 7] (mapv kf (drain heap))))))

(deftest remove-last-slot
  (testing "removing the physically last item needs no sift"
    (let [heap (h/make kf)
          a (box 1) b (box 2)]
      (h/push! heap a)
      (h/push! heap b)
      (is (true? (h/remove-item! heap b)))
      (is (= [1] (mapv kf (drain heap)))))))

(deftest randomized-heap-matches-sorted-oracle
  (doseq [seed (range 40)]
    (let [r (rng/make seed)
          heap (h/make kf)
          n (+ 5 (rng/next-int r 60))
          boxes (mapv (fn [_] (box (rng/next-int r 1000))) (range n))]
      (doseq [b boxes] (h/push! heap b))
      ;; remove a random third by identity, then drain
      (let [removed (set (take (quot n 3) (shuffle-with r boxes)))]
        (doseq [b removed] (h/remove-item! heap b))
        (let [expect (sort (map kf (remove removed boxes)))
              got (map kf (drain heap))]
          (is (= expect got) (str "seed " seed)))))))
