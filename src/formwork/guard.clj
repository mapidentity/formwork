(ns formwork.guard
  "Installs formwork's JVM guard for a user: one dependency in the user-level deps.edn puts
   resources/formwork/guard/user.clj on the classpath of every Clojure JVM that user starts.
   The guard does nothing until clojure.test is loaded; then failure reports are abbreviated
   and a watchdog stops test runs that hang (see test_guard.clj, hang.clj)."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [rewrite-clj.zip :as z]))

(def dep 'formwork/guard)

(def ^:private files
  {"formwork/hang.clj" "hang.clj"
   "formwork/test_guard.clj" "test_guard.clj"
   "formwork/guard/user.clj" "guard/user.clj"
   "formwork/guard/deps.edn" "guard/deps.edn"
   "formwork/guard/formwork_guard_marker" "guard/formwork_guard_marker"})

(defn- home [] (System/getProperty "user.home"))

(defn jvm-dir
  "Where the JVM-side files live for this user."
  []
  (str (or (System/getenv "FORMWORK_DATA_DIR")
           (str (or (System/getenv "XDG_DATA_HOME") (str (home) "/.local/share")) "/formwork"))
       "/jvm"))

(defn deps-file
  "The user-level deps.edn the Clojure CLI reads."
  []
  (let [xdg (some-> (System/getenv "XDG_CONFIG_HOME") (str "/clojure"))]
    (str (cond (System/getenv "CLJ_CONFIG") (System/getenv "CLJ_CONFIG")
               (and xdg (fs/exists? xdg)) xdg
               :else (str (home) "/.clojure"))
         "/deps.edn")))

(defn- materialize! []
  (let [dir (jvm-dir)]
    (doseq [[resource rel] files
            :let [f (fs/path dir rel)
                  content (slurp (io/resource resource))]]
      (fs/create-dirs (fs/parent f))
      (when-not (and (fs/exists? f) (= content (slurp (str f))))
        (spit (str f) content)))
    (str (fs/path dir "guard"))))

(defn- entry [text]
  (some-> (z/of-string text) (z/get :deps) (z/get dep)))

(defn- with-entry [text guard-dir]
  (let [zloc (z/of-string text)
        value {:local/root guard-dir}]
    (z/root-string (if-let [deps (z/get zloc :deps)]
                     (z/assoc deps dep value)
                     (z/assoc zloc :deps {dep value})))))

(defn- without-entry [text]
  (if-let [value (entry text)]
    (-> value z/remove z/remove z/root-string)       ; the value, then its key
    text))

(defn status []
  (let [f (deps-file)
        text (when (fs/exists? f) (slurp f))]
    {:deps-file f :dir (str (fs/path (jvm-dir) "guard"))
     :installed? (boolean (and text (entry text)))}))

(defn install! []
  (let [f (deps-file)
        guard-dir (materialize!)
        text (if (fs/exists? f) (slurp f) "{}")
        text (if (re-find #"\S" text) text "{}")
        new-text (with-entry text guard-dir)]
    (when (not= text new-text)
      (fs/create-dirs (fs/parent f))
      (spit f new-text))
    {:deps-file f :dir guard-dir :changed? (or (not (fs/exists? f)) (not= text new-text))}))

(defn uninstall! []
  (let [f (deps-file)]
    (if-not (fs/exists? f)
      {:deps-file f :changed? false}
      (let [text (slurp f)
            new-text (without-entry text)]
        (when (not= text new-text) (spit f new-text))
        {:deps-file f :changed? (not= text new-text)}))))
