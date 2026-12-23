(ns native
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def repo "https://github.com/TinyCC/tinycc")
(def commit "3d75aa81765c1231b00a54249e3febb3619f0fb0")
;; the TinyCC version and a build number, increment it for each release
(def version "0.9.28rc-1")

(def platform (artifact/platform))
(def os (:os platform))
(def arch (:arch platform))

(def lib-name ({:macos "libtcc.dylib" :linux "libtcc.so" :windows "libtcc.dll"} os))

(def tag (str "native-" version))

(defn archive-name [os arch]
  (str "tinycc-" version "-" (name os) "-" (name arch)))

(def macos-sdks
  ["/Library/Developer/CommandLineTools/SDKs/MacOSX.sdk"
   "/Applications/Xcode.app/Contents/Developer/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk"])

(defn- config [src]
  (merge {"TCC_VERSION" (pr-str (str/trim (slurp (fs/file src "VERSION"))))
          ({:aarch64 "TCC_TARGET_ARM64" :x86_64 "TCC_TARGET_X86_64"} arch) 1}
         (case os
           :macos {"TCC_TARGET_MACHO" 1
                   "CONFIG_CODESIGN" 1
                   "CONFIG_DWARF_VERSION" 4
                   "CONFIG_TCC_SYSINCLUDEPATHS"
                   (pr-str (str/join ":" (cons "{B}/include" (map #(str % "/usr/include") macos-sdks))))}
           :linux {"CONFIG_TRIPLET" (pr-str (str (name arch) "-linux-gnu"))}
           :windows {"TCC_TARGET_PE" 1})))

(defn- fetch-source [src]
  (fs/delete-tree src)
  (fs/create-dirs src)
  (let [git (partial shell {:dir (str src)} "git")]
    (git "init" "-q")
    (git "config" "core.autocrlf" "false")
    (git "fetch" "-q" "--depth" "1" repo commit)
    (git "checkout" "-q" "FETCH_HEAD")))

(defn- cc
  "Compiles file with the C compiler of the platform."
  [src file out shared?]
  (let [run (partial shell {:dir (str src) :extra-env {"MACOSX_DEPLOYMENT_TARGET" "11.0"}})]
    (case os
      :windows (apply run "cl" "-nologo" "-O2" "-W2" "-MT" "-GS-" file (str "-Fe" out)
                      (concat (when shared? ["-LD" "-DLIBTCC_AS_DLL"]) ["-link" "-opt:ref,icf"]))
      :macos (apply run "cc" "-O2" file "-o" out
                    (when shared? ["-dynamiclib" "-install_name" (str "@rpath/" lib-name)]))
      :linux (apply run "cc" "-O2" "-Wno-unused-result" file "-o" out
                    (concat (when shared? ["-shared" "-fPIC" (str "-Wl,-soname," lib-name)])
                            ["-lm" "-ldl" "-lpthread"])))))

(def runtime-sources
  "The sources of libtcc1.a."
  (concat [({:aarch64 "lib/lib-arm64.c" :x86_64 "lib/libtcc1.c"} arch)
           "lib/stdatomic.c" "lib/atomic.S" "lib/builtin.c" "lib/alloca.S" "lib/alloca-bt.S"]
          (case os
            :windows (map #(str "win32/lib/" %)
                          ["crt1.c" "crt1w.c" "wincrt1.c" "wincrt1w.c" "dllcrt1.c" "dllmain.c" "winex.c" "chkstk.S"])
            (concat ["lib/tcov.c"]
                    (when (= :x86_64 arch) ["lib/va_list.c"])
                    (when (= :linux os) ["lib/dsohandle.c"])
                    (when (= [:linux :aarch64] [os arch]) ["lib/armflush.c"])))))

(def runtime-objects
  "The sources of the object files next to libtcc1.a."
  (cond-> ["lib/runmain.c" "lib/bt-exe.c" "lib/bt-log.c" "lib/bcheck.c"]
    (= :windows os) (conj "lib/bt-dll.c")))

(defn- build-runtime
  "Compiles the runtime files of TinyCC with tcc itself."
  [src tcc home]
  (let [run (partial shell {:dir (str src)} tcc)
        object (fn [dir source] (str (fs/path dir (str (fs/strip-ext (fs/file-name source)) ".o"))))
        compile (fn [source out & opts]
                  (apply run (str "-B" home) "-I." "-c" source "-o" out opts))
        objects (str (fs/create-dirs (fs/path src "objects")))
        out (if (= :windows os) (fs/path home "lib") home)]
    (doseq [source runtime-sources]
      (compile source (object objects source)))
    (apply run "-ar" "rcs" (str (fs/path out "libtcc1.a")) (map #(object objects %) runtime-sources))
    (doseq [source runtime-objects]
      (apply compile source (object out source)
             (when (= "lib/bcheck.c" source) ["-bt"])))))

(defn build
  "Builds libtcc into target/ and zips it.

  The archive has the library in lib/ and the headers and runtime files in
  lib/tcc."
  [_]
  (let [target (fs/absolutize "target")
        archive (archive-name os arch)
        src (fs/path target "tinycc-src")
        out (fs/path target archive)
        home (fs/path out "lib" "tcc")
        tcc (str (fs/path src (if (= :windows os) "tcc.exe" "tcc")))
        zip (fs/path target (str archive ".zip"))]
    (fetch-source src)
    (fs/delete-tree out)
    (fs/create-dirs home)
    (spit (fs/file src "config.h")
          (str/join (for [[k v] (config src)] (str "#define " k " " v "\n"))))
    (cc src "libtcc.c" (str (fs/path out "lib" lib-name)) true)
    (cc src "tcc.c" tcc false)
    (when (= :windows os)
      (fs/copy-tree (fs/path src "win32" "include") (fs/path home "include"))
      (fs/create-dirs (fs/path home "lib"))
      (doseq [def-file (fs/glob (fs/path src "win32" "lib") "*.def")]
        (fs/copy def-file (fs/path home "lib"))))
    (fs/copy-tree (fs/path src "include") (fs/path home "include") {:replace-existing true})
    (fs/copy (fs/path src "tcclib.h") (fs/path home "include"))
    (build-runtime src tcc (str home))
    (doseq [f (fs/glob (fs/path out "lib") "*.{lib,exp}")]
      (fs/delete f))
    (fs/copy (fs/path src "COPYING") out)
    (fs/copy-tree "licenses/tinycc" (fs/path out "licenses"))
    (fs/move (fs/path out "licenses" "NOTICE") out)
    (spit (fs/file out "SOURCE") (str repo "/tree/" commit "\n"))
    (fs/delete-if-exists zip)
    (fs/zip zip [(str out)] {:root (str target)})
    (println (str zip))))

(defn source
  "Writes the TinyCC source of the pinned commit to a zip file in target/."
  [_]
  (let [src (fs/absolutize "target/tinycc-src")
        prefix (str "tinycc-" version)
        zip (str (fs/absolutize (fs/path "target" (str prefix "-source.zip"))))]
    (fetch-source src)
    (shell {:dir (str src)} "git" "archive" "--format=zip" (str "--prefix=" prefix "/") "-o" zip "HEAD")
    (println zip)))

(defn run-tests
  "Unzips the archive for this platform and runs test-native/tinycc.clj with it."
  {:org.babashka/cli {:spec {:jvm {:coerce :boolean :desc "Run on the JVM"}}}}
  [{:keys [jvm]}]
  (let [archive (archive-name os arch)
        dir (fs/path "target" "test")]
    (fs/delete-tree dir)
    (fs/unzip (fs/path "target" (str archive ".zip")) dir)
    (let [lib (str (fs/path dir archive "lib" lib-name))]
      (if jvm
        (shell "clojure" "-M:native" "test-native/tinycc.clj" lib)
        (shell "bb" "test-native/tinycc.clj" lib)))))

(defn manifest
  "Prints the babashka.artifact manifest for the archives in dir.
  Throws if tag is not native- and the version."
  {:org.babashka/cli {:spec {:tag {:require true :desc "Release tag"}
                             :dir {:default "target" :desc "Directory with the archives"}}}}
  [{:keys [tag dir]}]
  (when-not (= tag native/tag)
    (throw (ex-info (str "Expected tag " native/tag ", got " tag) {:tag tag})))
  (pprint/pprint
   {:artifacts
    (vec (for [[os arch lib] [[:macos :aarch64 "libtcc.dylib"]
                              [:macos :x86_64 "libtcc.dylib"]
                              [:linux :aarch64 "libtcc.so"]
                              [:linux :x86_64 "libtcc.so"]
                              [:windows :x86_64 "libtcc.dll"]]
               :let [archive (archive-name os arch)
                     zip (fs/path dir (str archive ".zip"))]]
           (merge {:os os :arch arch}
                  (when (= :linux os) {:libc :glibc})
                  {:url (str "https://github.com/babashka/babashka.tinycc/releases/download/" tag "/" archive ".zip")
                   :sha256 (artifact/sha256 zip)
                   :file (str archive "/lib/" lib)})))}))

(defn release
  "Tags the current commit with the version of the binaries and pushes the tag."
  [_]
  (shell "git" "tag" tag)
  (shell "git" "push" "origin" tag))

(defn download-manifest
  "Writes the manifest of the release for tag to resources/."
  [_]
  (shell "gh" "release" "download" tag "-p" "manifest.edn" "--clobber"
         "-D" "resources/META-INF/babashka/artifacts/org.babashka/tinycc"))
