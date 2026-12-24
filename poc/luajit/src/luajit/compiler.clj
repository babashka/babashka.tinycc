(ns luajit.compiler
  "Compiles a subset of Clojure to Lua source."
  (:require [clojure.string :as str]))

(def max-integer
  "The largest long that a Lua number holds exactly."
  9007199254740992)

(defn- unsupported [message form]
  (throw (ex-info (str message ": " (pr-str form)) {:type ::unsupported :form form})))

(defn- infix [op]
  (fn [& args] (str "(" (str/join (str " " op " ") args) ")")))

(defn- call [f]
  (fn [& args] (str f "(" (str/join ", " args) ")")))

(def ^:private ops
  "Map of symbol to [min-args max-args emit]."
  {'+ [1 nil (infix "+")]
   '- [1 nil (fn [& args] (if (next args) (apply (infix "-") args) (str "(-" (first args) ")")))]
   '* [1 nil (infix "*")]
   '/ [2 nil (infix "/")]
   'mod [2 2 (infix "%")]
   'rem [2 2 (call "math.fmod")]
   'quot [2 2 (call "quot")]
   'inc [1 1 #(str "(" % " + 1)")]
   'unchecked-inc [1 1 #(str "(" % " + 1)")]
   'dec [1 1 #(str "(" % " - 1)")]
   'long [1 1 #(str "quot(" % ", 1)")]
   'double [1 1 identity]
   '= [2 2 (infix "==")]
   'not= [2 2 (infix "~=")]
   '< [2 2 (infix "<")]
   '> [2 2 (infix ">")]
   '<= [2 2 (infix "<=")]
   '>= [2 2 (infix ">=")]
   'not [1 1 #(str "(not " % ")")]
   'nil? [1 1 #(str "(" % " == nil)")]
   'min [1 nil (call "math.min")]
   'max [1 nil (call "math.max")]
   'str [1 nil (fn [& args] (str "(" (str/join " .. " (map #(str "str(" % ")") args)) ")"))]
   'get [2 2 #(str "(" %1 ")[" %2 "]")]
   'count [1 1 #(str "#(" % ")")]
   'assoc! [3 3 (call "assoc")]})

(def ^:private prelude
  "local math = math
local function quot(a, b) local q = a / b; if q < 0 then return math.ceil(q) end; return math.floor(q) end
local function str(x) if x == nil then return \"\" end; return tostring(x) end
local function assoc(t, k, v) t[k] = v; return t end
")

(defn- fresh [{:keys [counter]} sym]
  (str (munge (name sym)) "_" (swap! counter inc)))

(defn- bind [ctx sym]
  (when-not (simple-symbol? sym)
    (unsupported "Destructuring is not supported" sym))
  (let [lua-name (fresh ctx sym)]
    [(assoc-in ctx [:locals sym] lua-name) lua-name]))

(defn- lua-symbol [{:keys [locals free] :as ctx} sym]
  (cond
    (locals sym) (locals sym)
    (contains? #{"math" "Math"} (namespace sym)) (str "math." (name sym))
    :else (or (@free sym)
              (get (swap! free assoc sym (fresh ctx sym)) sym))))

(defn- literal [form]
  (cond
    (nil? form) "nil"
    (boolean? form) (str form)
    (string? form) (pr-str form)
    (keyword? form) (pr-str (subs (str form) 1))
    (integer? form) (if (<= (- max-integer) form max-integer)
                      (str "(" form ")")
                      (unsupported "Integer does not fit in a Lua number" form))
    (number? form) (str "(" (double form) ")")
    :else (unsupported "Literal is not supported" form)))

(defn- core-name [sym]
  (if (= "clojure.core" (namespace sym)) (symbol (name sym)) sym))

(defn- head
  "Returns the unqualified operator of form, or nil if it is a local."
  [{:keys [locals shadowed]} form]
  (let [sym (when (seq? form) (first form))]
    (when (and (symbol? sym) (not (locals sym)) (not (shadowed sym)))
      (core-name sym))))

(defn- expand
  "Returns the expansion of form in a vector, or nil if form is not a macro call."
  [form]
  (let [expanded (macroexpand-1 form)]
    (when-not (identical? expanded form) [expanded])))

(declare expression statement)

(defn- arguments
  "Returns [statements expressions] that evaluate forms from left to right."
  [ctx forms]
  (let [results (mapv #(expression ctx %) forms)]
    (if (every? (comp empty? first) results)
      ["" (mapv second results)]
      (reduce (fn [[statements names] [before value]]
                (let [temp (fresh ctx 'arg)]
                  [(str statements before "local " temp " = " value ";\n") (conj names temp)]))
              ["" []]
              results))))

(defn- function
  "Returns [statements expression] for the fn form args."
  [ctx [fn-name & more :as args]]
  (let [[fn-name [params & body]] (if (symbol? fn-name) [fn-name more] ['f args])
        _ (when (or (not (vector? params)) (some #{'&} params))
            (unsupported "Only one fixed arity is supported" params))
        [ctx lua-name] (bind ctx fn-name)
        [body-ctx names] (reduce (fn [[ctx names] param]
                                   (let [[ctx lua-name] (bind ctx param)]
                                     [ctx (conj names lua-name)]))
                                 [ctx []] params)
        body-ctx (dissoc body-ctx :recur)]
    [(str "local function " lua-name "(" (str/join ", " names) ")\n"
          (statement body-ctx (cons 'do body) {:dest :return})
          "end;\n")
     lua-name]))

(defn- expression
  "Returns [statements expression] for form."
  [ctx form]
  (let [op (head ctx form)]
    (cond
      (symbol? form) ["" (lua-symbol ctx form)]
      (= {} form) ["" "{}"]
      (not (seq? form)) ["" (literal form)]
      (empty? form) (unsupported "Literal is not supported" form)
      (contains? '#{fn fn*} op) (function ctx (rest form))
      (contains? '#{let let* loop loop* if do} op)
      (let [temp (fresh ctx 'tmp)]
        [(str "local " temp ";\n" (statement (dissoc ctx :recur) form {:dest temp})) temp])
      (= 'recur op) (unsupported "Can only recur from tail position" form)
      (ops op) (let [[min-args max-args emit] (ops op)
                     n (count (rest form))]
                 (when (or (< n min-args) (and max-args (> n max-args)))
                   (unsupported "Wrong number of arguments" form))
                 (let [[statements args] (arguments ctx (rest form))]
                   [statements (apply emit args)]))
      :else (if-let [[expanded] (when op (expand form))]
              (expression ctx expanded)
              (let [[statements [f & args]] (arguments ctx form)]
                [statements (apply (call f) args)])))))

(defn- finish [value {:keys [dest after]}]
  (case dest
    :return (str "do return " value " end;\n")
    :ignore (str "do local _ = " value " end;\n" after)
    (str dest " = " value ";\n" after)))

(defn- binding-pairs [form]
  (let [bindings (second form)]
    (when-not (and (vector? bindings) (even? (count bindings)))
      (unsupported "Invalid bindings" form))
    (partition 2 bindings)))

(defn- let-bindings
  "Returns [ctx statements names] for the bindings of form."
  [ctx form]
  (reduce (fn [[ctx statements names] [sym init]]
            (let [[before value] (expression ctx init)
                  [ctx lua-name] (bind ctx sym)]
              [ctx (str statements before "local " lua-name " = " value ";\n") (conj names lua-name)]))
          [ctx "" []]
          (binding-pairs form)))

(defn- statement
  "Returns Lua statements that evaluate form and store the value in :dest of target.
  The statements in :after of target follow, unless form is a recur."
  [ctx form target]
  (let [op (head ctx form)]
    (case op
      do (let [forms (or (next form) [nil])]
           (str (str/join (map #(str "do\n" (statement (dissoc ctx :recur) % {:dest :ignore}) "end;\n")
                               (butlast forms)))
                (statement ctx (last forms) target)))
      (let let*) (let [[body-ctx statements] (let-bindings ctx form)]
                   (str "do\n" statements
                        (statement body-ctx (cons 'do (nnext form)) target)
                        "end;\n"))
      (loop loop*) (let [[_ statements names] (let-bindings ctx form)
                         [body-ctx copies]
                         (reduce (fn [[ctx copies] [sym lua-name]]
                                   (let [[ctx copy] (bind ctx sym)]
                                     [ctx (str copies "local " copy " = " lua-name ";\n")]))
                                 [ctx ""]
                                 (map vector (map first (binding-pairs form)) names))]
                     (str "do\n" statements
                          "while true do\n" copies
                          (statement (assoc body-ctx :recur names) (cons 'do (nnext form))
                                     (assoc target :after "do break end;\n"))
                          "end;\nend;\n"
                          (:after target)))
      if (let [[_ test then else] form
               [before value] (expression ctx test)]
           (str "do\n" before "if " value " then\n"
                (statement ctx then target)
                "else\n"
                (statement ctx else target)
                "end;\nend;\n"))
      recur (let [names (:recur ctx)
                  args (rest form)]
              (when-not names
                (unsupported "Can only recur from the tail position of a loop" form))
              (when-not (= (count names) (count args))
                (unsupported "Wrong number of arguments" form))
              (let [[statements values] (arguments ctx args)]
                (str statements
                     (when (seq names)
                       (str (str/join ", " names) " = " (str/join ", " values) ";\n")))))
      (if-let [[expanded] (when (and op (not (ops op)) (not (contains? '#{fn fn*} op))) (expand form))]
        (statement ctx expanded target)
        (let [[statements value] (expression ctx form)]
          (str "do\n" statements (finish value target) "end;\n"))))))

(defn compile-fn
  "Compiles args, the arguments of a fn form, to Lua.
  shadowed is the set of Clojure locals around the form.
  Returns a map of :source and :captures.
  The :source returns a Lua function that takes the values of the symbols in
  :captures and returns the compiled function."
  [args shadowed]
  (let [free (atom {})
        ctx {:locals {} :shadowed shadowed :free free :counter (atom 0)}
        [statements value] (function ctx args)
        captures (vec @free)]
    {:source (str prelude
                  "return function(" (str/join ", " (map second captures)) ")\n"
                  statements "return " value ";\nend")
     :captures (mapv first captures)}))
