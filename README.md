# babashka.tinycc

Compile and call C from Clojure with [TinyCC](https://repo.or.cz/tinycc.git), on
[babashka](https://github.com/babashka/babashka) and the JVM.

The TinyCC library is downloaded on first use with
[babashka.artifact](https://github.com/babashka/babashka.artifact). Binaries are
available for macOS and Linux (glibc) on aarch64 and x86_64, and for Windows on
x86_64.

To use C library headers such as `string.h` on macOS, install the Xcode command
line tools. On Linux, install the C library development files, such as
`libc6-dev`.

This library requires JDK 25 or newer, or babashka. On Linux, it requires
babashka 1.13.233 or newer.

## Use

To define a Clojure function in C, use `tcc/defn` with the argument types, the
return type and the C code:

```clojure
(require '[babashka.ffi :as ffi]
         '[babashka.tinycc :as tcc])

(tcc/defn add
  "Adds two ints."
  [:int :int] :int
  "int add(int a, int b) { return a + b; }")

(add 1 2) ;;=> 3
```

The types are those of [babashka.ffi](https://github.com/babashka/ffi). A `-` in
the name is a `_` in C. To use another C name, set `:symbol` in the attribute
map. The code stays in memory until the process exits.

To call one C function from another, declare it in C and pass its var in
`:externs`. The value of `add` is a Clojure function, which C cannot call. The
var also holds the pointer to the C function:

```clojure
(tcc/defn twice
  {:externs {"add" #'add}}
  [:int] :int
  "int add(int, int);
   int twice(int a) { return add(a, a); }")

(twice 5) ;;=> 10
```

Evaluate a `tcc/defn` again to replace the function. C functions that use it in
`:externs` call the old one until you evaluate them again.

To call a Clojure function from C, pass a babashka.ffi callback in `:externs`. A
callback is already a pointer, so pass its value and not a var:

```clojure
(def square
  (ffi/callback (ffi/global-arena) (fn [x] (* x x)) [:int] :int))

(tcc/defn sum-squares
  {:externs {"square" square}}
  [:int] :int
  "int square(int);
   int sum_squares(int n) {
     int sum = 0;
     for (int i = 1; i <= n; i++) sum += square(i);
     return sum;
   }")

(sum-squares 10) ;;=> 385
```

To redefine the Clojure function without compiling the C code again, pass its var
to `ffi/callback`:

```clojure
(defn square-fn [x] (* x x))

(def square
  (ffi/callback (ffi/global-arena) #'square-fn [:int] :int))
```

To compile code with more than one function, or to release the code, use
`tcc/compile` with an arena. Get each function with `tcc/get-symbol`:

```clojure
(ffi/with-open [arena (ffi/confined-arena)]
  (let [code (tcc/compile arena "int inc_int(int x) { return x + 1; }
                                 int dec_int(int x) { return x - 1; }")
        inc-int (ffi/cfn (tcc/get-symbol code "inc_int") [:int] :int)
        dec-int (ffi/cfn (tcc/get-symbol code "dec_int") [:int] :int)]
    [(inc-int 1) (dec-int 1)])) ;;=> [2 0]
```

Do not call the functions after the arena closes.

An error in C code, such as an invalid pointer, can stop the whole process.

A C error throws an exception with the message of the compiler:

```clojure
(tcc/defn wrong [:int] :int
  "int wrong(int a) { return a + b; }")
;; wrong:1: error: 'b' undeclared
```

## Options

The `tcc/compile` function accepts these options in a map after the code. The
`tcc/defn` macro accepts them in the attribute map.

| Option | Value |
|---|---|
| `:externs` | map of C name to a pointer or a var of `tcc/defn` |
| `:defines` | map of preprocessor symbol to value |
| `:include-paths` | directories to search for headers |
| `:files` | C files, object files and libraries to add |
| `:libraries` | names of libraries to link, such as `"z"` |
| `:library-paths` | directories to search for libraries |
| `:options` | string of TinyCC command line options |

## JVM

On the JVM, enable native access:

```shell
clojure -J--enable-native-access=ALL-UNNAMED -M script.clj
```

## Development

```shell
bb test
clojure -M:test
```

To build and test the TinyCC library, run these tasks. They need git and a C
compiler: `cc`, or `cl` on Windows.

```shell
bb native:build
bb native:test
```

To release new binaries, push a tag of the TinyCC commit and a revision, such as
`native-3d75aa8-1`. When the release is available, commit its manifest:

```shell
gh release download native-3d75aa8-1 -p manifest.edn --clobber \
  -D resources/META-INF/babashka/artifacts/org.babashka/tinycc
```

## License

MIT License. See [LICENSE](LICENSE).

The TinyCC archives have other licenses. TinyCC has the LGPL, and some of its
runtime files have other terms. See [NOTICE](licenses/tinycc/NOTICE), which is
in each archive with the license texts. Each native release also has the TinyCC
source.
