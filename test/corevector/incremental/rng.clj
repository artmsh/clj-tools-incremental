(ns corevector.incremental.rng
  "Deterministic, portable LCG. `rand-int` is unseedable on all three target
   runtimes, and seeded reproducibility is what makes the fuzz oracles useful,
   so the suite carries its own generator.

   Numerically constrained to stay well inside 63-bit signed range: the largest
   intermediate is `a * x` < 2^61, so no host sees an overflow (clz turns
   integer overflow into an uncatchable panic).")

(def ^:private a 1103515245)
(def ^:private c 12345)
(def ^:private m 2147483648)                                ; 2^31

(defn make
  "A generator seeded by `seed`. State is a plain atom holding the LCG value."
  [seed]
  (atom (mod (+ (mod seed m) 1) m)))

(defn next-int
  "Uniform-ish integer in [0, n). O(1)."
  [rng n]
  (let [x (swap! rng (fn [s] (mod (+ (* a s) c) m)))]
    (mod (quot x 65536) n)))

(defn pick
  "A uniformly chosen element of the non-empty vector `v`."
  [rng v]
  (nth v (next-int rng (count v))))
