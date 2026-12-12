(ns formwork.kondo
  "Where the clj-kondo executable comes from. clj-kondo is a native binary, so none of these
   needs Java. In order:

     1. FORMWORK_CLJ_KONDO   a path, or `none` to switch linting off
     2. `clj-kondo` on the PATH
     3. the copy Babashka keeps in its pod repository ($BABASHKA_PODS_DIR, default
        ~/.babashka/pods), which `formwork setup` fetches from the pod registry when neither
        of the above exists — the same way any Babashka program gets a pod.

   Nothing is downloaded except by `formwork setup`. Without clj-kondo formwork works without
   diagnostics (and `formwork doctor` says so)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def pinned-version
  "The clj-kondo version formwork fetches when there is none on the machine."
  "2026.12.07")

(defn- pods-dir []
  (or (System/getenv "BABASHKA_PODS_DIR")
      (str (fs/path (System/getProperty "user.home") ".babashka" "pods"))))

(defn- exe-name [] (if (fs/windows?) "clj-kondo.exe" "clj-kondo"))

(defn pod-copy
  "The clj-kondo executable in Babashka's pod repository for `version`, or nil. The registry
   files it under the manifest's pod name, so the organisation part is not fixed."
  [version]
  (let [repo (fs/path (pods-dir) "repository")]
    (when (fs/directory? repo)
      (->> (fs/glob repo (str "*/clj-kondo/" version "/**/" (exe-name)))
           (filter fs/executable?)
           (map str)
           sort
           first))))

(defn- fetch!
  "Lets Babashka download clj-kondo from the pod registry into its pod repository. Returns the
   executable's path, or nil when that failed."
  [version]
  (try
    (let [load-pod (requiring-resolve 'babashka.pods/load-pod)
          unload-pod (requiring-resolve 'babashka.pods/unload-pod)]
      ;; the download messages go to stdout, which may be a hook's JSON answer
      (binding [*out* *err*]
        (load-pod 'clj-kondo/clj-kondo version)
        (try (unload-pod 'clj-kondo/clj-kondo) (catch Exception _ nil))))
    (pod-copy version)
    (catch Exception _ nil)))

(defn locate
  "{:path p :source s} for the clj-kondo to use, without downloading anything;
   {:disabled true} when switched off; nil when there is none yet."
  []
  (let [env (some-> (System/getenv "FORMWORK_CLJ_KONDO") str/trim not-empty)]
    (cond
      (= "none" env) {:disabled true :source "FORMWORK_CLJ_KONDO=none"}
      env {:path env :source "FORMWORK_CLJ_KONDO"}
      :else (or (some-> (fs/which "clj-kondo") str (#(hash-map :path % :source "PATH")))
                (some-> (pod-copy pinned-version) (#(hash-map :path % :source "Babashka pod repository")))))))

(def ^:private resolved (atom nil))

(defn executable
  "Path of the clj-kondo executable; nil when linting is off or clj-kondo is not installed.
   Nothing is downloaded here: that is `formwork setup` (install!). Decided once per process."
  []
  (:path (or @resolved
             (reset! resolved (or (locate) {:missing true})))))

(defn install!
  "Fetches the pinned clj-kondo through Babashka's pod registry. Returns its path or nil."
  []
  (when-let [p (fetch! pinned-version)]
    (reset! resolved {:path p :source "Babashka pod repository"})
    p))
