(ns babashka.tinycc
  "Compiles C code in memory with TinyCC."
  (:refer-clojure :exclude [compile defn])
  (:require
   [babashka.artifact :as artifact]
   [babashka.ffi :as ffi :refer [defcfn]]
   [babashka.fs :as fs]
   [clojure.string :as str]))

(def ^:private lib-file (delay (artifact/file 'org.babashka/tinycc)))
(def ^:private lib (delay (ffi/load-library @lib-file)))

(defcfn ^:private tcc-new {:library lib} "tcc_new" [] :pointer)
(defcfn ^:private tcc-delete {:library lib} "tcc_delete" [:pointer] :void)
(defcfn ^:private tcc-set-lib-path {:library lib} "tcc_set_lib_path" [:pointer :string] :void)
(defcfn ^:private tcc-set-error-func {:library lib} "tcc_set_error_func" [:pointer :pointer :pointer] :void)
(defcfn ^:private tcc-set-options {:library lib} "tcc_set_options" [:pointer :string] :int)
(defcfn ^:private tcc-set-output-type {:library lib} "tcc_set_output_type" [:pointer :int] :int)
(defcfn ^:private tcc-add-include-path {:library lib} "tcc_add_include_path" [:pointer :string] :int)
(defcfn ^:private tcc-define-symbol {:library lib} "tcc_define_symbol" [:pointer :string :string] :void)
(defcfn ^:private tcc-add-library-path {:library lib} "tcc_add_library_path" [:pointer :string] :int)
(defcfn ^:private tcc-add-library {:library lib} "tcc_add_library" [:pointer :string] :int)
(defcfn ^:private tcc-add-file {:library lib} "tcc_add_file" [:pointer :string] :int)
(defcfn ^:private tcc-add-symbol {:library lib} "tcc_add_symbol" [:pointer :string :pointer] :int)
(defcfn ^:private tcc-compile-string {:library lib} "tcc_compile_string" [:pointer :string] :int)
(defcfn ^:private tcc-relocate {:library lib} "tcc_relocate" [:pointer] :int)
(defcfn ^:private tcc-get-symbol {:library lib} "tcc_get_symbol" [:pointer :string] :pointer)

(defcfn ^:private newlocale "newlocale" [:int :string :pointer] :pointer)
(defcfn ^:private uselocale "uselocale" [:pointer] :pointer)

(def ^:private lc-numeric-mask
  "LC_NUMERIC_MASK in locale.h."
  (if (str/starts-with? (System/getProperty "os.name") "Mac") 16 2))

(def ^:private c-locale (delay (newlocale lc-numeric-mask "C" ffi/null)))

(defn- with-c-locale
  "Calls f with the C locale on the current thread, so TinyCC reads 1.5 as 1.5."
  [f]
  (if (fs/windows?)
    (f)
    (let [previous (uselocale @c-locale)]
      (try (f) (finally (uselocale previous))))))

(def ^:private output-memory 1)

(def ^:private fedora-library-path "/usr/lib64")

(def ^:private messages (atom []))

(def ^:private on-message
  (delay
    (ffi/callback (ffi/global-arena)
                  (fn [_ message] (swap! messages conj (ffi/ptr->string message)) nil)
                  [:pointer :pointer] :void)))

(defn- symbol-pointer [[sym value]]
  (let [pointer (or (::pointer (meta value)) value)]
    (when-not (ffi/pointer? pointer)
      (throw (ex-info (str "Not a pointer or a function of babashka.tinycc/defn: " sym " " (pr-str value))
                      {:symbol sym :value value})))
    pointer))

(def ^:private option-keys
  [:options :include-paths :defines :files :library-paths :libraries :externs])

(defn- compile-state
  [state src {:keys [options include-paths defines files library-paths libraries externs]
              ::keys [file-name]}]
  (let [check (fn [result]
                (when (neg? result)
                  (throw (ex-info (str/join "\n" @messages)
                                  {:type ::compile-error :src src :messages @messages}))))]
    (tcc-set-lib-path state (str (fs/path (fs/parent @lib-file) "tcc")))
    (tcc-set-error-func state ffi/null @on-message)
    (when options (check (tcc-set-options state options)))
    (check (tcc-set-output-type state output-memory))
    (doseq [path include-paths] (check (tcc-add-include-path state (str path))))
    (doseq [[k v] defines] (tcc-define-symbol state (name k) (some-> v str)))
    (doseq [[sym _ :as entry] externs] (check (tcc-add-symbol state sym (symbol-pointer entry))))
    (check (tcc-compile-string state (if file-name (str "#line 1 \"" file-name "\"\n" src) src)))
    (doseq [file files] (check (tcc-add-file state (str file))))
    (doseq [path (cond-> (vec library-paths)
                   (fs/exists? fedora-library-path) (conj fedora-library-path))]
      (check (tcc-add-library-path state (str path))))
    (doseq [library libraries] (check (tcc-add-library state library)))
    (check (tcc-relocate state))))

(clojure.core/defn compile
  "Compiles the C code in src in memory and returns the compiled code.
  Use it with get-symbol.
  arena is a babashka.ffi arena that owns the code and releases it when it closes.
  opts may hold:

  - :externs: map of C name to a pointer or a function of babashka.tinycc/defn that src can use
  - :defines: map of preprocessor symbol to value
  - :include-paths: directories to search for headers
  - :files: C files, object files and libraries to add
  - :libraries: names of libraries to link, such as \"z\"
  - :library-paths: directories to search for libraries
  - :options: string of tcc command line options

  Prints compiler warnings to *err*.
  Throws with the messages of the compiler if src does not compile.
  The ex-data then has :type :babashka.tinycc/compile-error, :src and :messages."
  ([arena src] (compile arena src nil))
  ([arena src opts]
   (locking messages
     (reset! messages [])
     (let [state (tcc-new)]
       (try
         (with-c-locale #(compile-state state src opts))
         (catch Throwable e
           (tcc-delete state)
           (throw e)))
       (when-let [warnings (seq @messages)]
         (binding [*out* *err*]
           (run! println warnings)))
       {:arena arena
        :state (ffi/reinterpret state 0 arena tcc-delete)}))))

(clojure.core/defn get-symbol
  "Returns a pointer to the C function or global variable sym in compiled.
  compiled is the return value of compile.
  The pointer is valid until the arena of compiled closes.
  Throws if compiled does not contain sym."
  [{:keys [arena state]} sym]
  (let [pointer (tcc-get-symbol state sym)]
    (when (ffi/null? pointer)
      (throw (ex-info (str "Symbol not found: " sym) {:symbol sym})))
    (ffi/reinterpret pointer 0 arena)))

(defmacro defn
  "Defines name as the function with that name in the C code src:

      (tcc/defn add
        \"Adds two ints.\"
        [:int :int] :int
        \"int add(int a, int b) { return a + b; }\")

  The C name is the munged name, or :symbol in the attribute map.
  argtypes and rettype are babashka.ffi types.
  The attribute map also accepts the options of compile.
  The code stays in memory until the process exits.
  Throws in the same way as compile and get-symbol."
  {:arglists '([name docstring? attr-map? argtypes rettype src])}
  [name & args]
  (let [[docstring args] (if (string? (first args)) [(first args) (rest args)] [nil args])
        [attr-map args] (if (map? (first args)) [(first args) (rest args)] [nil args])
        _ (when-not (= 3 (count args))
            (throw (ex-info "babashka.tinycc/defn needs argtypes, a return type and C code" {:name name})))
        [argtypes rettype src] args
        c-name (:symbol attr-map (munge (str name)))
        attrs (cond-> (apply dissoc attr-map :symbol option-keys)
                docstring (assoc :doc docstring))
        pointer (gensym "pointer")]
    `(let [~pointer (get-symbol (compile (ffi/global-arena) ~src
                                         ~(assoc (select-keys attr-map option-keys) ::file-name c-name))
                                ~c-name)]
       (def ~(vary-meta name merge attrs)
         (vary-meta (ffi/cfn ~pointer ~argtypes ~rettype) assoc ::pointer ~pointer)))))
