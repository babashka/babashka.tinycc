# LuaJIT proof of concept

Compile a subset of Clojure to Lua and run it with
[LuaJIT](https://luajit.org), on babashka and the JVM.

```clojure
(require '[luajit :as lua])

(lua/defn sum-squares [n]
  (loop [i 1 sum 0]
    (if (> i n) sum (recur (inc i) (+ sum (* i i))))))

(sum-squares 10) ;;=> 385

(let [scale 2.5]
  (mapv (lua/fn [x] (* x scale)) [1 2 3])) ;;=> [2.5 5 7.5]
```

To see the generated Lua, use `(lua/source sum-squares)`.

Numbers are doubles. An integral result returns as a long. Keywords in Lua code
are strings.

Run these tasks in this directory. The build needs make and a C compiler.

```shell
bb build
bb test
bb bench
```

To use another LuaJIT library, set `LUAJIT_LIB` to its path.
