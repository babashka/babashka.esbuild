(ns build
  (:require [babashka.artifact :as artifact]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]
            [shim]
            [versions])
  (:import [java.util.zip ZipFile]))

(def lib 'org.babashka/libesbuild)
(def version (versions/libesbuild "."))
(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))
(def basis (delay (b/create-basis {:project "deps.edn"})))

(defn- size [f]
  (let [n (.length (java.io.File. (str f)))]
    (if (< n 1048576)
      (format "%.0f KB" (/ n 1024.0))
      (format "%.1f MB" (/ n 1048576.0)))))

(defn- m2-dir []
  (str (java.io.File. (System/getProperty "user.home")
                      (str ".m2/repository/" (str/replace (namespace lib) "." "/")
                           "/" (name lib) "/" version))))

(def esbuild-version
  (str "v" (first (str/split version #"-"))))

(def platforms
  #{[:macos :aarch64] [:macos :x86_64]
    [:linux :aarch64] [:linux :x86_64]
    [:windows :x86_64]})

(def manifest-path "META-INF/babashka/artifacts/org.babashka/libesbuild/manifest.edn")

(def source-hash (shim/source-hash "."))

(defn- built-from-sources?
  "The esbuild version and the shim source hash are linked into each shared
  library, so a stale binary does not carry the ones this jar claims."
  [in]
  (with-open [in in]
    (let [s (slurp in :encoding "ISO-8859-1")]
      (and (str/includes? s esbuild-version)
           (str/includes? s source-hash)))))

(defn- problems
  "Returns a sequence of problems with the manifest and the zip files in dir."
  [dir]
  (let [manifest (fs/path dir manifest-path)
        artifacts (when (fs/exists? manifest)
                    (:artifacts (edn/read-string (slurp (fs/file manifest)))))
        zip-path #(subs (:url %) (count "classpath:"))
        expected (into #{manifest-path} (map zip-path) artifacts)
        found (when (fs/directory? dir)
                (->> (fs/glob dir "**")
                     (filter fs/regular-file?)
                     (map #(str/replace (str (fs/relativize dir %)) "\\" "/"))))]
    (concat
     (for [platform (sort (remove (set (map (juxt :os :arch) artifacts)) platforms))]
       (str "missing platform " platform))
     (for [path (sort (remove expected found))]
       (str "unexpected file " path))
     (for [{:keys [sha256 file] :as artifact} artifacts
           :let [path (zip-path artifact)
                 zip (fs/path dir path)
                 problem (cond
                           (not (fs/exists? zip)) "missing"
                           (not= sha256 (artifact/sha256 zip)) "wrong SHA-256"
                           :else (with-open [zf (ZipFile. (fs/file zip))]
                                   (if-let [entry (.getEntry zf file)]
                                     (when-not (built-from-sources? (.getInputStream zf entry))
                                       "not built from the current sources")
                                     (str "missing " file))))]
           :when problem]
       (str path ": " problem)))))

(defn- ensure-natives! []
  (when (seq (problems "resources"))
    (println "shims missing or stale, running bb natives --all")
    (let [{:keys [exit]} (b/process {:command-args ["bb" "natives" "--all"] :dir ".."})]
      (when-not (zero? exit)
        (throw (ex-info "bb natives --all failed" {:exit exit}))))))

(defn- verify-jar!
  "Clojars keeps every version it accepts, so a jar that is missing a platform
  must not leave this machine."
  []
  (fs/with-temp-dir [dir {}]
    (fs/unzip jar-file dir)
    (doseq [path ["META-INF/MANIFEST.MF" "META-INF/maven" "META-INF/licenses"]]
      (fs/delete-tree (fs/path dir path)))
    (when-let [problems (seq (problems dir))]
      (throw (ex-info (str "Invalid jar " jar-file ":\n" (str/join "\n" problems)
                           "\nRun bb natives --all")
                      {:problems problems})))))

(defn clean [_]
  (b/delete {:path "target"})
  (println "deleted target"))

(defn jar [_]
  (ensure-natives!)
  (b/delete {:path class-dir})
  (b/copy-dir {:src-dirs ["resources"] :target-dir class-dir})
  (b/copy-file {:src "LICENSE-esbuild.md"
                :target (str class-dir "/META-INF/licenses/esbuild/LICENSE.md")})
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis @basis
                :src-dirs []
                :scm {:url "https://github.com/babashka/babashka.esbuild"
                      :tag version}
                :pom-data
                [[:description "The esbuild shared libraries for babashka.esbuild"]
                 [:url "https://github.com/babashka/babashka.esbuild"]
                 [:licenses
                  [:license
                   [:name "MIT License"]
                   [:url "https://opensource.org/license/mit/"]]]]})
  (b/jar {:class-dir class-dir :jar-file jar-file})
  (verify-jar!)
  (println "wrote" jar-file (str "(" (size jar-file) ")"))
  (println "platforms:" (count platforms)))

(defn install [_]
  (jar nil)
  (b/install {:basis @basis
              :lib lib
              :version version
              :jar-file jar-file
              :class-dir class-dir})
  (println "installed" (str lib) version "to" (m2-dir)))

(defn deploy [_]
  (jar nil)
  (println "deploying" (str lib) version "to Clojars")
  (dd/deploy {:installer :remote
              :artifact jar-file
              :pom-file (b/pom-path {:lib lib :class-dir class-dir})})
  (println "deployed" (str lib) version))
