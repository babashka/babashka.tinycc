(ns luajit-test
  (:require [clojure.test :refer [deftest is testing]]
            [luajit :as lua]))

(lua/defn sum-squares [n]
  (loop [i 1 sum 0]
    (if (> i n) sum (recur (inc i) (+ sum (* i i))))))

(lua/defn fib [n]
  (if (< n 2) n (+ (fib (- n 1)) (fib (- n 2)))))

(lua/defn twice [n]
  (* 2 (sum-squares n)))

(lua/defn collatz [n]
  (loop [n n steps 0]
    (cond
      (= 1 n) steps
      (= 0 (mod n 2)) (recur (quot n 2) (inc steps))
      :else (recur (inc (* 3 n)) (inc steps)))))

(deftest call-test
  (is (= 385 (sum-squares 10)))
  (is (= 6765 (fib 20)))
  (is (= 111 (collatz 27)))
  (testing "a Lua function calls another one"
    (is (= 770 (twice 10)))))

(deftest value-test
  (let [id (lua/fn [x] x)]
    (doseq [value [nil true false 1 -1 1.5 "" "h\u00e9llo" 9007199254740992]]
      (is (= value (id value))))
    (is (thrown-with-msg? Exception #"does not fit" (id 9007199254740993)))
    (is (thrown-with-msg? Exception #"Cannot pass" (id {:a 1}))))
  (is (= [-3 -1 2] [((lua/fn [a b] (quot a b)) -7 2)
                    ((lua/fn [a b] (rem a b)) -7 2)
                    ((lua/fn [a b] (mod a b)) -7 3)])))

(deftest capture-test
  (testing "Clojure locals are captured by value"
    (let [scale 2.5
          fs (mapv (fn [offset] (lua/fn [x] (+ offset (* x scale)))) [0 100])]
      (is (= [10 110] (mapv #(% 4) fs)))))
  (testing "a local shadows an operator"
    (let [+ (fn [a b] (* a b))]
      (is (= 12 ((lua/fn [a b] (+ a b)) 3 4)))))
  (testing "a Clojure function is called from Lua"
    (let [seen (atom [])
          log (fn [x] (swap! seen conj x) x)]
      (is (= 6 ((lua/fn [] (dotimes [i 3] (log i)) (+ (log 2) (log 4))))))
      (is (= [0 1 2 2 4] @seen)))))

(deftest closure-test
  (testing "a Lua closure returns to Clojure"
    (let [adder (lua/fn [n] (fn [x] (+ x n)))]
      (is (= 7 ((adder 3) 4)))))
  (testing "a closure in a loop captures the value of its iteration"
    (is (= 0 ((lua/fn []
                (let [first-fn (loop [i 0 f nil]
                                 (if (< i 3)
                                   (recur (inc i) (if f f (fn [] i)))
                                   f))]
                  (first-fn))))))))

(deftest expression-test
  (testing "a loop returns the value of a loop in its tail position"
    (is (= 18 ((lua/fn [n]
                 (loop [i 0 total 0]
                   (if (< i n)
                     (recur (inc i) (loop [j 0 total total]
                                      (if (< j n) (recur (inc j) (+ total i j)) total)))
                     total)))
               3)))
    (is (= 5 ((lua/fn [] (loop [i 0] (if (< i 3) (recur (inc i)) (loop [j i] (if (< j 5) (recur (inc j)) j)))))))))
  (testing "and stops at the first false value"
    (let [boom (fn [] (throw (ex-info "boom" {})))]
      (is (false? ((lua/fn [x] (and (< x 1) (boom))) 2)))))
  (testing "arguments are evaluated from left to right"
    (let [seen (atom [])
          log (fn [x] (swap! seen conj x) x)]
      (is (= 6 ((lua/fn [] (+ (log 1) (let [y (log 2)] y) (log 3))))))
      (is (= [1 2 3] @seen))))
  (testing "assoc! and get use a Lua table"
    (is (= "b=2" ((lua/fn []
                    (let [t (assoc! {} "b" 2)]
                      (str "b=" (get t "b")))))))))

(deftest error-test
  (testing "a Lua error throws and the state stays usable"
    (is (thrown-with-msg? Exception #"arithmetic" ((lua/fn [x] (+ x 1)) nil)))
    (is (= 385 (sum-squares 10))))
  (testing "an exception in a Clojure function is the cause"
    (let [boom (fn [] (throw (ex-info "boom" {:a 1})))
          e (try ((lua/fn [] (boom))) (catch Exception e e))]
      (is (= "boom" (ex-message e)))
      (is (= {:a 1} (ex-data (ex-cause e)))))))
