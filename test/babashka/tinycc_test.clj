(ns babashka.tinycc-test
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.tinycc :as tcc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [clojure.lang ExceptionInfo]))

(tcc/defn add
  "Adds two ints."
  [:int :int] :int
  "int add(int a, int b) { return a + b; }")

(tcc/defn sum-squares {:externs {"square" (ffi/callback (ffi/global-arena) (fn [x] (* x x)) [:int] :int)}}
  [:int] :int
  "int square(int);
   int sum_squares(int n) {
     int sum = 0;
     for (int i = 1; i <= n; i++) sum += square(i);
     return sum;
   }")

(tcc/defn positive? [:int] :bool
  "_Bool positive_QMARK_(int x) { return x > 0; }")

(tcc/defn ^:private renamed {:symbol "original" :defines {"N" 3}} [] :int
  "int original(void) { return N; }")

(tcc/defn twice {:externs {"add" add}} [:int] :int
  "int add(int, int);
   int twice(int a) { return add(a, a); }")

(deftest defn-test
  (testing "a C function is callable from Clojure"
    (is (= 3 (add 1 2))))
  (testing "the docstring and metadata are on the var"
    (is (= "Adds two ints." (:doc (meta #'add))))
    (is (:private (meta #'renamed)))
    (is (not (contains? (meta #'renamed) :defines))))
  (testing "the name is munged to a C name"
    (is (true? (positive? 1))))
  (testing "C calls Clojure"
    (is (= 14 (sum-squares 3))))
  (testing ":symbol sets the C name"
    (is (= 3 (renamed))))
  (testing "C calls a tcc/defn function"
    (is (= 10 (twice 5))))
  (testing "an error contains the C name and line"
    (is (thrown-with-msg? ExceptionInfo #"broken:2: error: 'x' undeclared"
                          (eval `(tcc/defn ~'broken [] :int "int broken(void) {\n return x;\n}")))))
  (testing "ex-data of an error has the type, code and messages"
    (let [src "int broken(void) { return x; }"
          e (try (eval `(tcc/defn ~'broken [] :int ~src))
                 (catch Exception e (first (filter ex-data (iterate ex-cause e)))))]
      (is (= {:type ::tcc/compile-error :src src :messages ["broken:1: error: 'x' undeclared"]}
             (ex-data e)))))
  (testing "a name that is not in the C code throws"
    (is (thrown-with-msg? ExceptionInfo #"Symbol not found: other"
                          (eval `(tcc/defn ~'other [] :int "int f(void) { return 1; }"))))))

(defn increment [x] (inc x))

(deftest redefinition-test
  (testing "C calls the old function until its tcc/defn is evaluated again"
    (binding [*ns* (the-ns 'babashka.tinycc-test)]
      (let [callee #(eval `(tcc/defn ~'callee [] :int ~(str "int callee(void) { return " % "; }")))
            caller #(eval '(tcc/defn caller {:externs {"callee" callee}} [] :int
                             "int callee(void); int caller(void) { return callee(); }"))
            call #((deref (ns-resolve 'babashka.tinycc-test %)))]
        (callee 1)
        (caller)
        (callee 2)
        (is (= [2 1] [(call 'callee) (call 'caller)]))
        (is (thrown? Exception (callee "x")))
        (is (= 2 (call 'callee)))
        (caller)
        (is (= 2 (call 'caller))))))
  (testing "C calls the new root value of a var in a callback"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [callback (ffi/callback arena #'increment [:int] :int)
            code (tcc/compile arena "int g(int); int f(int x) { return g(x); }" {:externs {"g" callback}})
            f (ffi/cfn (tcc/get-symbol code "f") [:int] :int)]
        (is (= 6 (f 5)))
        (with-redefs [increment (fn [x] (* 10 x))]
          (is (= 50 (f 5))))))))

(defn run
  "Compiles src, calls f with args and returns the result."
  [src opts f argtypes rettype & args]
  (ffi/with-open [arena (ffi/confined-arena)]
    (apply (ffi/cfn (tcc/get-symbol (tcc/compile arena src opts) f) argtypes rettype) args)))

(deftest locale-test
  (testing "a decimal number in C keeps its fraction in a locale with a decimal comma"
    (let [set-locale #(run "#include <locale.h>
                            int f(const char *name) { return setlocale(LC_NUMERIC, name) != 0; }"
                           nil "f" [:string] :int %)]
      (try
        (when (zero? (set-locale "nl_NL.UTF-8"))
          (println "Locale nl_NL.UTF-8 is not installed"))
        (is (= 1.5 (run "double f(void) { return 1.5; }" nil "f" [] :double)))
        (finally (set-locale ""))))))

(deftest compile-test
  (testing "several functions and a global variable come from one compile"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [code (tcc/compile arena "int counter = 5;
                                     int inc_counter(void) { return ++counter; }
                                     int dec_counter(void) { return --counter; }")
            inc-counter (ffi/cfn (tcc/get-symbol code "inc_counter") [] :int)
            dec-counter (ffi/cfn (tcc/get-symbol code "dec_counter") [] :int)]
        (is (= [6 7 6] [(inc-counter) (inc-counter) (dec-counter)]))
        (is (= 6 (ffi/read (ffi/reinterpret (tcc/get-symbol code "counter") 4) :int)))
        (is (thrown-with-msg? ExceptionInfo #"Symbol not found: missing"
                              (tcc/get-symbol code "missing"))))))
  (testing "a struct is passed by value"
    (let [point [:struct [[:x :int] [:y :int]]]]
      (is (= {:x 2 :y 1}
             (run "struct point { int x, y; };
                   struct point swap(struct point p) { struct point q = {p.y, p.x}; return q; }"
                  nil "swap" [point] point {:x 1 :y 2})))))
  (testing "a system header and the C library are available"
    (is (= 3 (run "#include <string.h>
                   int len(const char *s) { return strlen(s); }"
                  nil "len" [:string] :int "abc"))))
  (testing ":defines sets preprocessor symbols"
    (is (= 42 (run "#ifdef FLAG
                    int f(void) { return N; }
                    #endif"
                   {:defines {"N" 42 "FLAG" nil}} "f" [] :int))))
  (testing ":include-paths and :files use other files"
    (fs/with-temp-dir [dir {}]
      (spit (fs/file dir "seven.h") "int seven(void);")
      (spit (fs/file dir "seven.c") "int seven(void) { return 7; }")
      (is (= 14 (run "#include \"seven.h\"
                      int f(void) { return seven() * 2; }"
                     {:include-paths [dir] :files [(fs/path dir "seven.c")]} "f" [] :int)))))
  (testing ":options sets command line options"
    (is (= 9 (run "int f(void) { return N; }" {:options "-DN=9"} "f" [] :int))))
  (testing "a warning is printed to *err*"
    (let [err (java.io.StringWriter.)]
      (binding [*err* err]
        (run "int f(void) { char *p = 1; return p != 0; }" nil "f" [] :int))
      (is (str/includes? (str err) "warning:"))))
  (testing "an unknown library throws"
    (is (thrown-with-msg? ExceptionInfo #"library 'nosuchlib' not found"
                          (run "int f(void) { return 1; }" {:libraries ["nosuchlib"]} "f" [] :int))))
  (testing "a value in :externs that is not a pointer throws"
    (is (thrown-with-msg? ExceptionInfo #"Not a pointer or a function of babashka.tinycc/defn: g"
                          (run "int f(void) { return 1; }" {:externs {"g" run}} "f" [] :int)))))
