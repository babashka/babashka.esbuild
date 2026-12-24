(ns natives
  "Builds the esbuild shim into libesbuild/resources.

  bb natives        builds for this machine
  bb natives --all  cross compiles every platform, needs zig"
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [shim])
  (:import [java.time Instant]))

(def targets
  "Every platform in the libesbuild jar. The darwin C compilers come with
  Xcode, the others with zig. A glibc version pins the oldest Linux the
  library loads on."
  [{:os :macos :arch :aarch64 :lib "libesbuild.dylib" :goos "darwin" :goarch "arm64"
    :cc ["clang" "-arch" "arm64"]}
   {:os :macos :arch :x86_64 :lib "libesbuild.dylib" :goos "darwin" :goarch "amd64"
    :cc ["clang" "-arch" "x86_64"]}
   {:os :linux :arch :aarch64 :libc :glibc :lib "libesbuild.so" :goos "linux" :goarch "arm64"
    :cc ["zig" "cc" "-target" "aarch64-linux-gnu.2.17"]}
   {:os :linux :arch :x86_64 :libc :glibc :lib "libesbuild.so" :goos "linux" :goarch "amd64"
    :cc ["zig" "cc" "-target" "x86_64-linux-gnu.2.17"]}
   {:os :windows :arch :x86_64 :lib "esbuild.dll" :goos "windows" :goarch "amd64"
    :cc ["zig" "cc" "-target" "x86_64-windows-gnu"]}])

(def dir "libesbuild")

(defn esbuild-version []
  (str/trim (:out (p/shell {:out :string :dir dir}
                           "go list -m -f {{.Version}} github.com/evanw/esbuild"))))

(defn- host? [target]
  (let [{:keys [os arch]} (artifact/platform)]
    (= [os arch] [(:os target) (:arch target)])))

(defn- platform-name [{:keys [os arch]}]
  (str (name os) "-" (name arch)))

(defn build-target
  "Builds the shared library for target and zips it into libesbuild/resources.
  Returns the manifest entry of the zip file."
  [{:keys [lib goos goarch cc] :as target} version hash]
  (let [platform (platform-name target)
        out-dir (fs/path "target" "natives" platform)
        out (fs/path out-dir lib)
        zip-path (str "META-INF/org.babashka/libesbuild/" platform ".zip")
        zip (fs/path dir "resources" zip-path)]
    (fs/delete-tree (fs/path dir out-dir))
    (fs/create-dirs (fs/path dir out-dir))
    (println "building" platform)
    (p/shell {:dir dir
              :extra-env (cond-> {"CGO_ENABLED" "1" "GOOS" goos "GOARCH" goarch}
                           (not (host? target)) (assoc "CC" (str/join " " cc)))}
             "go" "build" "-buildmode=c-shared"
             "-ldflags" (str "-s -w -X main.esbuildVersion=" version
                             " -X main.sourceHash=" hash)
             "-o" (str out) "shim.go")
    (println " " (format "%.1f MB" (/ (fs/size (fs/path dir out)) 1048576.0)))
    (fs/create-dirs (fs/parent zip))
    ;; a fixed modified time keeps the hash of the zip file stable
    (fs/set-last-modified-time (fs/path dir out) (Instant/parse "2020-01-01T00:00:00Z"))
    (fs/zip zip [(fs/path dir out)] {:root (str (fs/path dir out-dir))})
    (assoc (select-keys target [:os :arch :libc])
           :url (str "classpath:" zip-path)
           :sha256 (artifact/sha256 zip)
           :file lib)))

(defn- write-manifest! [artifacts]
  (let [f (fs/path dir "resources" "META-INF" "babashka" "artifacts"
                   "org.babashka" "libesbuild" "manifest.edn")]
    (fs/create-dirs (fs/parent f))
    (spit (fs/file f) (with-out-str (pprint/pprint {:artifacts artifacts})))))

(defn build
  "Builds the esbuild shim into libesbuild/resources."
  {:org.babashka/cli {:spec {:all {:desc "Cross compile every platform, needs zig"
                                   :coerce :boolean}}}}
  [{:keys [all]}]
  (when (and all (not (fs/which "zig")))
    (println "--all needs zig for the linux and windows targets: brew install zig")
    (System/exit 1))
  (let [version (esbuild-version)
        hash (shim/source-hash dir)
        chosen (if all targets (filter host? targets))]
    (println "esbuild" version "shim" hash)
    (fs/delete-tree (fs/path dir "resources"))
    (write-manifest! (mapv #(build-target % version hash) chosen))))
