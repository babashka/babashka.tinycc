# babashka.tinycc

[![bb compatible](https://raw.githubusercontent.com/babashka/babashka/master/logo/badge.svg)](https://book.babashka.org#badges)

Compile and call C from Clojure with [TinyCC](https://repo.or.cz/tinycc.git), on
[babashka](https://github.com/babashka/babashka) and the JVM. You do not need to
install a C compiler.

This library may still undergo some changes. Breaking changes will be documented
in the [changelog](CHANGELOG.md). Check it before upgrading.

## Quickstart

Add the library to `deps.edn` or `bb.edn`:

```clojure
{:deps {org.babashka/tinycc {:git/url "https://github.com/babashka/babashka.tinycc"
                             :git/sha "<latest-sha>"}}}
```

On Linux, install the C library development files:

```shell
apt install libc6-dev # Debian and Ubuntu
dnf install glibc-devel # Fedora
```

Write a function in C and call it, here the fast inverse square root adapted from
[Quake III](https://github.com/id-Software/Quake-III-Arena/blob/dbe4ddb10315479fc00086f08e25d968b4b43c49/code/game/q_math.c#L552-L572):

```clojure
(require '[babashka.tinycc :as tcc])

(tcc/defn fast-inv-sqrt [:float] :float
  "float fast_inv_sqrt(float x) {
     float half = 0.5f * x;
     int i = *(int *) &x; // evil floating point bit level hacking
     i = 0x5f3759df - (i >> 1);
     x = *(float *) &i;
     return x * (1.5f - half * x * x);
   }")

(fast-inv-sqrt 4.0) ;;=> 0.49915358
```

## Examples

Draw the Mandelbrot set:

```clojure
(tcc/defn mandelbrot [] :string
  "char *mandelbrot(void) {
     static char out[23 * 73 + 1];
     char *p = out;
     for (int row = 0; row < 23; row++) {
       for (int col = 0; col < 72; col++) {
         double cr = col / 24.0 - 2.1, ci = row / 10.0 - 1.1, r = 0, i = 0;
         int n = 0;
         while (n < 90 && r * r + i * i < 4) {
           double t = r * r - i * i + cr;
           i = 2 * r * i + ci;
           r = t;
           n++;
         }
         *p++ = \" .:-=+*#%@\"[n / 10];
       }
       *p++ = '\\n';
     }
     return out;
   }")

(print (mandelbrot))
```

```text
                                               . ..
                                              ..:-
                                            .+@@@@-.
                                      .    ..@@@@@..       .
                                    .-@-.@@@@@@@@@@@@@:..=.:.
                                   ...@@@@@@@@@@@@@@@@@@@@=.
                    .             .-@@@@@@@@@@@@@@@@@@@@@@@. .
                     .-...:.:.  ..@@@@@@@@@@@@@@@@@@@@@@@@@@.
                    ..:@@@@@@@@..=@@@@@@@@@@@@@@@@@@@@@@@@@@-
                 ....@@@@@@@@@@@*@@@@@@@@@@@@@@@@@@@@@@@@@@@
   @@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@..
                 ....@@@@@@@@@@@*@@@@@@@@@@@@@@@@@@@@@@@@@@@
                    ..:@@@@@@@@..=@@@@@@@@@@@@@@@@@@@@@@@@@@-
                     .-...:.:.  ..@@@@@@@@@@@@@@@@@@@@@@@@@@.
                    .             .-@@@@@@@@@@@@@@@@@@@@@@@. .
                                   ...@@@@@@@@@@@@@@@@@@@@=.
                                    .-@-.@@@@@@@@@@@@@:..=.:.
                                      .    ..@@@@@..       .
                                            .+@@@@-.
                                              ..:-
                                               . ..
```

Use macros and structs from a C header, here to get the width of the terminal on
macOS and Linux:

```clojure
(tcc/defn terminal-width [] :int
  "#include <sys/ioctl.h>
   int terminal_width(void) {
     struct winsize size = {0};
     ioctl(1, TIOCGWINSZ, &size);
     return size.ws_col;
   }")

(terminal-width) ;;=> 120
```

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

The types, such as `:int`, come from
[babashka.ffi](https://github.com/babashka/ffi). The name is munged to a C name,
so `sum-squares` is `sum_squares` in C. To use another C name, set `:symbol` in
the attribute map. Code compiled with `tcc/defn` stays in memory until the
process exits.

To call one C function from another, declare it in C and pass it in `:externs`:

```clojure
(tcc/defn twice
  {:externs {"add" add}}
  [:int] :int
  "int add(int, int);
   int twice(int a) { return add(a, a); }")

(twice 5) ;;=> 10
```

Functions can be redefined at the REPL like any other function. C code is linked
when it is compiled, so after redefining `add`, also evaluate the functions that
have it in `:externs`. Reloading the namespace does this for you.

To call a Clojure function from C, pass a babashka.ffi callback in `:externs`:

```clojure
(defn square [x] (* x x))

(tcc/defn sum-squares
  {:externs {"square" (ffi/callback (ffi/global-arena) #'square [:int] :int)}}
  [:int] :int
  "int square(int);
   int sum_squares(int n) {
     int sum = 0;
     for (int i = 1; i <= n; i++) sum += square(i);
     return sum;
   }")

(sum-squares 10) ;;=> 385
```

With the var `#'square`, C calls the new function after you redefine `square`.

To compile code with more than one function, or to free the compiled code from
memory, use `tcc/compile` with an arena. Get each function with
`tcc/get-symbol`:

```clojure
(ffi/with-open [arena (ffi/confined-arena)]
  (let [code (tcc/compile arena "int inc_int(int x) { return x + 1; }
                                 int dec_int(int x) { return x - 1; }")
        inc-int (ffi/cfn (tcc/get-symbol code "inc_int") [:int] :int)
        dec-int (ffi/cfn (tcc/get-symbol code "dec_int") [:int] :int)]
    [(inc-int 1) (dec-int 1)])) ;;=> [2 0]
```

Do not call the functions after the arena closes.

A C error throws an exception with the message of the compiler:

```clojure
(tcc/defn wrong [:int] :int
  "int wrong(int a) { return a + b; }")
;; wrong:1: error: 'b' undeclared
```

The `ex-data` has the messages in `:messages` and
`:babashka.tinycc/compile-error` as `:type`.

An error while C code runs, such as the use of an invalid pointer, can stop the
whole process.

## Options

The `tcc/compile` function accepts these options in a map after the code. The
`tcc/defn` macro accepts them in the attribute map.

| Option | Value |
|---|---|
| `:externs` | map of C name to a pointer or a function of `tcc/defn` |
| `:defines` | map of preprocessor symbol to value |
| `:include-paths` | directories to search for headers |
| `:files` | C files, object files and libraries to add |
| `:libraries` | names of libraries to link, such as `"z"` |
| `:library-paths` | directories to search for libraries |
| `:options` | string of TinyCC command line options |

## Requirements

This library requires JDK 25 or newer, or babashka. On Linux, it requires
babashka 1.13.233 or newer, or a dev build:

```shell
bash <(curl -s https://raw.githubusercontent.com/babashka/babashka/master/install) --dev-build --dir /tmp
```

The TinyCC library is downloaded on first use with
[babashka.artifact](https://github.com/babashka/babashka.artifact). It is
available for macOS and Linux (glibc) on aarch64 and x86_64, and for Windows on
x86_64.

On Linux, this library requires the C library development files, such as
`libc6-dev`. To use C library headers such as `string.h` on macOS, install the
Xcode command line tools.

## JVM

On the JVM, enable native access:

```shell
clojure -J--enable-native-access=ALL-UNNAMED -M script.clj
```

## Development

```shell
bb test:bb
bb test:jvm
```

To build and test the TinyCC library, run these tasks. They need git and a C
compiler: `cc`, or `cl` on Windows.

```shell
bb native:build
bb native:test
```

## License

MIT License. See [LICENSE](LICENSE).

The TinyCC archives have other licenses. TinyCC has the LGPL, and some of its
runtime files have other terms. See [NOTICE](licenses/tinycc/NOTICE), which is
in each archive with the license texts. Each native release also has the TinyCC
source.
