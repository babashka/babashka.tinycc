(ns bench
  (:require [babashka.tinycc :as tcc]
            [luajit :as lua]))

(defn sci-sum [n]
  (loop [i 1 sum 0.0]
    (if (> i n) sum (recur (inc i) (+ sum (* i i))))))

(tcc/defn tcc-sum [:double] :double
  "double tcc_sum(double n) {
     double sum = 0;
     for (double i = 1; i <= n; i++) sum += i * i;
     return sum;
   }")

(lua/defn lua-sum [n]
  (loop [i 1 sum 0]
    (if (> i n) sum (recur (inc i) (+ sum (* i i))))))

(defn- measure
  "Returns the best time per call in nanoseconds of 5 runs."
  [f n calls]
  (apply min (repeatedly 5 #(let [start (System/nanoTime)]
                              (dotimes [_ calls] (f n))
                              (/ (- (System/nanoTime) start) (double calls))))))

(defn run
  "Prints the time per call of a sum of squares."
  [_]
  (assert (= (sci-sum 1000) (tcc-sum 1000.0) (double (lua-sum 1000))))
  (println (format "%10s %14s %14s %14s" "n" "clojure ns" "tinycc ns" "luajit ns"))
  (doseq [[n calls sci-calls] [[1 20000 20000] [100 20000 2000] [10000 2000 20] [10000000 5 1]]]
    (println (format "%10d %14.0f %14.0f %14.0f" n
                     (measure sci-sum n sci-calls)
                     (measure tcc-sum (double n) calls)
                     (measure lua-sum n calls)))))
