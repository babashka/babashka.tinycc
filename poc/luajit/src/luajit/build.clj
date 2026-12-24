(ns luajit.build
  (:require [babashka.fs :as fs]
            [babashka.process :refer [shell]]))

(def commit "b82d612fe6d4d9901e63cb9fb9d7ddd201b03180")

(defn build
  "Downloads the LuaJIT source and builds it into target/luajit."
  [_]
  (let [dir (str (fs/create-dirs "target/luajit"))
        archive "target/luajit.tar.gz"]
    (shell "curl" "-sSLf" "-o" archive
           (str "https://codeload.github.com/LuaJIT/LuaJIT/tar.gz/" commit))
    (shell "tar" "xzf" archive "-C" dir "--strip-components" "1")
    (shell {:dir dir :extra-env {"MACOSX_DEPLOYMENT_TARGET" "11.0"}} "make" "-j4")))
