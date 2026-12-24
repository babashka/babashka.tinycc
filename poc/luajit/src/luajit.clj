(ns luajit
  "Compiles a subset of Clojure to machine code with LuaJIT."
  (:refer-clojure :exclude [defn fn])
  (:require [babashka.ffi :as ffi :refer [defcfn]]
            [babashka.fs :as fs]
            [luajit.compiler :as compiler]))

(def ^:private lib
  (delay (ffi/load-library (str (fs/absolutize (or (System/getenv "LUAJIT_LIB")
                                                   "target/luajit/src/libluajit.so"))))))

(defcfn ^:private new-state {:library lib} "luaL_newstate" [] :pointer)
(defcfn ^:private open-libs {:library lib} "luaL_openlibs" [:pointer] :void)
(defcfn ^:private load-source {:library lib} "luaL_loadstring" [:pointer :string] :int)
(defcfn ^:private new-ref {:library lib} "luaL_ref" [:pointer :int] :int)
(defcfn ^:private pcall {:library lib} "lua_pcall" [:pointer :int :int :int] :int)
(defcfn ^:private get-top {:library lib} "lua_gettop" [:pointer] :int)
(defcfn ^:private set-top {:library lib} "lua_settop" [:pointer :int] :void)
(defcfn ^:private raw-geti {:library lib} "lua_rawgeti" [:pointer :int :int] :void)
(defcfn ^:private value-type {:library lib} "lua_type" [:pointer :int] :int)
(defcfn ^:private to-boolean {:library lib} "lua_toboolean" [:pointer :int] :int)
(defcfn ^:private to-number {:library lib} "lua_tonumber" [:pointer :int] :double)
(defcfn ^:private to-string {:library lib} "lua_tolstring" [:pointer :int :pointer] :string)
(defcfn ^:private push-value {:library lib} "lua_pushvalue" [:pointer :int] :void)
(defcfn ^:private push-nil {:library lib} "lua_pushnil" [:pointer] :void)
(defcfn ^:private push-boolean {:library lib} "lua_pushboolean" [:pointer :int] :void)
(defcfn ^:private push-number {:library lib} "lua_pushnumber" [:pointer :double] :void)
(defcfn ^:private push-string {:library lib} "lua_pushstring" [:pointer :string] :void)
(defcfn ^:private push-closure {:library lib} "lua_pushcclosure" [:pointer :pointer :int] :void)

(def ^:private registry -10000)

(def ^:private state
  (delay (doto (new-state) open-libs)))

(def ^:private host-error (atom nil))

(def ^:private host-refs (atom {}))

(declare lua-fn push-host-fn)

(clojure.core/defn- push [L value]
  (cond
    (number? value) (if (and (integer? value)
                             (not (<= (- compiler/max-integer) value compiler/max-integer)))
                      (throw (ex-info (str "Integer does not fit in a Lua number: " value) {:value value}))
                      (push-number L (double value)))
    (nil? value) (push-nil L)
    (boolean? value) (push-boolean L (if value 1 0))
    (string? value) (push-string L value)
    (::ref (meta value)) (raw-geti L registry (::ref (meta value)))
    (or (fn? value) (var? value)) (push-host-fn L value)
    :else (throw (ex-info (str "Cannot pass to Lua: " (pr-str value)) {:value value}))))

(clojure.core/defn- pull [L index]
  (case (int (value-type L index))
    0 nil
    1 (= 1 (to-boolean L index))
    3 (let [number (to-number L index)]
        (if (and (== number (Math/rint number)) (<= (abs number) compiler/max-integer))
          (long number)
          number))
    4 (to-string L index ffi/null)
    6 (do (push-value L index)
          (lua-fn (new-ref L registry) nil))
    (throw (ex-info "Cannot return this Lua value to Clojure" {:lua-type (value-type L index)}))))

(clojure.core/defn- check [L status]
  (when-not (zero? status)
    (let [message (to-string L -1 ffi/null)
          [cause] (reset-vals! host-error nil)]
      (throw (ex-info (str message) {:type ::error} cause)))))

(clojure.core/defn- call-ref [ref args]
  (locking state
    (let [L @state
          top (get-top L)]
      (try
        (raw-geti L registry ref)
        (run! #(push L %) args)
        (check L (pcall L (count args) 1 0))
        (pull L -1)
        (finally (set-top L top))))))

(clojure.core/defn- lua-fn [ref source]
  (with-meta (clojure.core/fn [& args] (call-ref ref args))
    {::ref ref ::source source}))

(def ^:private load-chunk
  "Returns the value of a Lua chunk.
  Loads each chunk once."
  (memoize
   (clojure.core/fn [source]
     (locking state
       (let [L @state
             top (get-top L)]
         (try
           (check L (load-source L source))
           (check L (pcall L 0 1 0))
           (pull L -1)
           (finally (set-top L top))))))))

(def ^:private wrap-host-fn
  "return function(f)
     return function(...)
       local ok, value = f(...)
       if ok then return value end
       error(value, 0)
     end
   end")

(clojure.core/defn- host-callback [f]
  (ffi/callback (ffi/global-arena)
                (clojure.core/fn [L]
                  (try
                    (let [value (apply f (mapv #(pull L %) (range 1 (inc (get-top L)))))]
                      (push-boolean L 1)
                      (push L value))
                    (catch Throwable e
                      (reset! host-error e)
                      (push-boolean L 0)
                      (push-string L (str (ex-message e)))))
                  2)
                [:pointer] :int))

(clojure.core/defn- push-host-fn [L f]
  (when-not (@host-refs f)
    (let [wrap (load-chunk wrap-host-fn)
          top (get-top L)]
      (raw-geti L registry (::ref (meta wrap)))
      (push-closure L (host-callback f) 0)
      (check L (pcall L 1 1 0))
      (swap! host-refs assoc f (new-ref L registry))
      (set-top L top)))
  (raw-geti L registry (@host-refs f)))

(clojure.core/defn instantiate
  "Returns the function that source compiles to, with values as its captures."
  [source values]
  (vary-meta (apply (load-chunk source) values) assoc ::source source))

(clojure.core/defn source
  "Returns the Lua source of f."
  [f]
  (::source (meta f)))

(defmacro fn
  "Returns a function that LuaJIT runs.
  args are a name or absent, a vector of parameters and the body.
  Clojure locals and vars in the body are captured by value."
  [& args]
  (let [{:keys [source captures]} (compiler/compile-fn args (set (keys &env)))]
    `(instantiate ~source ~captures)))

(defmacro defn
  "Defines name as a function that LuaJIT runs.
  See fn."
  {:arglists '([name params & body])}
  [name params & body]
  `(def ~name (luajit/fn ~name ~params ~@body)))
