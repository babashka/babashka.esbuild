(ns babashka.esbuild.internal
  {:no-doc true}
  (:require [babashka.artifact :as artifact]
            [babashka.ffi :as ffi :refer [defcfn]]
            [babashka.json :as json]
            [clojure.string :as str]))

(defonce lib
  (ffi/load-library (or (not-empty (System/getenv "BABASHKA_ESBUILD_LIB")) (artifact/file 'org.babashka/libesbuild))))

(defcfn -version "esbuild_version" [] :pointer)
(defcfn -transform "esbuild_transform" [:string :string] :pointer)
(defcfn -build "esbuild_build" [:string] :pointer)
(defcfn -analyze-metafile "esbuild_analyze_metafile" [:string :string] :pointer)
(defcfn -free "esbuild_free" [:pointer] :void)

(defn take-result [p]
  (try (json/read-str (ffi/ptr->string p))
       (finally (-free p))))

(defn camel [s]
  (let [[head & tail] (str/split s #"-")]
    (apply str head (map str/capitalize tail))))

(defn encode [opts]
  (json/write-str
   (reduce-kv (fn [m k v]
                (assoc m (camel (name k)) (if (keyword? v) (name v) v)))
              {} opts)))

(defn check! [{:keys [errors] :as result}]
  (when (seq errors)
    (throw (ex-info (:text (first errors)) {:type :babashka.esbuild/error :errors errors})))
  (cond-> (dissoc result :errors)
    (empty? (:warnings result)) (dissoc :warnings)))
