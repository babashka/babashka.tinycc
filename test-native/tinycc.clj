;; Compiles and calls C with the libtcc at the given path.
;;
;;   bb test-native/tinycc.clj <path of libtcc>

(require '[babashka.ffi :as ffi]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def lib-file (.getAbsoluteFile (io/file (first *command-line-args*))))
(def lib (ffi/load-library (str lib-file)))

(def tcc-new (ffi/cfn lib "tcc_new" [] :pointer))
(def set-lib-path (ffi/cfn lib "tcc_set_lib_path" [:pointer :string] :void))
(def set-error-func (ffi/cfn lib "tcc_set_error_func" [:pointer :pointer :pointer] :void))
(def set-output-type (ffi/cfn lib "tcc_set_output_type" [:pointer :int] :int))
(def add-symbol (ffi/cfn lib "tcc_add_symbol" [:pointer :string :pointer] :int))
(def compile-string (ffi/cfn lib "tcc_compile_string" [:pointer :string] :int))
(def relocate (ffi/cfn lib "tcc_relocate" [:pointer] :int))
(def get-symbol (ffi/cfn lib "tcc_get_symbol" [:pointer :string] :pointer))

(def errors (atom []))
(def on-error
  (ffi/callback (ffi/global-arena)
                (fn [_ message] (swap! errors conj (ffi/ptr->string message)) nil)
                [:pointer :pointer] :void))
(def square (ffi/callback (ffi/global-arena) (fn [x] (* x x)) [:int] :int))

(defn compile-c [source sym argtypes rettype]
  (let [state (tcc-new)]
    (reset! errors [])
    (set-lib-path state (str (io/file (.getParentFile lib-file) "tcc")))
    (set-error-func state ffi/null on-error)
    (set-output-type state 1)
    (add-symbol state "square" square)
    (when (and (zero? (compile-string state source))
               (zero? (relocate state)))
      (ffi/cfn (get-symbol state sym) argtypes rettype))))

(defn check [label expected actual]
  (when-not (= expected actual)
    (println "FAIL" label "expected" (pr-str expected) "got" (pr-str actual) @errors)
    (System/exit 1))
  (println "ok" label))

(check "a function compiles and runs" 3
       ((compile-c "int add(int a, int b) { return a + b; }" "add" [:int :int] :int) 1 2))
(check "floating point works" 2.5
       ((compile-c "double half(double x) { return x / 2; }" "half" [:double] :double) 5.0))
(check "C calls Clojure" 14
       ((compile-c "int square(int); int f(int n) { int t = 0; for (int i = 1; i <= n; i++) t += square(i); return t; }"
                   "f" [:int] :int) 3))
(check "a system header and the C library work" "n=42"
       ((compile-c "#include <stdio.h>\nchar *f(int n) { static char b[32]; snprintf(b, sizeof b, \"n=%d\", n); return b; }"
                   "f" [:int] :string) 42))
(check "a C error is reported" true
       (and (nil? (compile-c "int f(void) { return x; }" "f" [] :int))
            (str/includes? (str/join @errors) "'x' undeclared")))
(shutdown-agents)
