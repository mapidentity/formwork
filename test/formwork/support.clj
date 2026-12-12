(ns formwork.support
  "Helpers of the end-to-end tests: a temporary root per test, the real launcher as a separate
   process, a PATH without Java or the Clojure CLI unless a test asks for one."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def launcher (str (fs/absolutize "bin/formwork")))

;; ------------------------------------------------------------------ environment

(def ^:private tools
  "What a machine with only Babashka (and the shell) has."
  ["bb" "bash" "sh" "env" "setsid" "dirname" "readlink" "cat" "ls" "mkdir" "rm" "cp" "mv" "make"
   "grep" "sed" "head" "tail" "sort" "tr" "wc" "touch" "sleep" "git" "printf" "echo" "true" "false"])

(def ^:dynamic *dirs* nil)

(defn no-java-bin [& [kondo?]]
  (let [d (fs/path (:root *dirs*) (if kondo? "bin-no-java" "bin-bb-only"))]
    (when-not (fs/exists? d)
      (fs/create-dirs d)
      (doseq [t (cond-> tools kondo? (conj "clj-kondo"))
              :let [w (fs/which t)]
              :when w]
        (fs/create-sym-link (fs/path d t) w)))
    (str d)))

(defn env [& [{:keys [java? kondo? extra path-prefix] :or {kondo? true}}]]
  (merge {"PATH" (str (when path-prefix (str path-prefix ":"))
                      (if java? (System/getenv "PATH") (no-java-bin kondo?)))
          "HOME" (System/getenv "HOME")
          "XDG_CACHE_HOME" (str (fs/path (:root *dirs*) "cache"))
          "XDG_CONFIG_HOME" (str (fs/path (:root *dirs*) "config"))
          "BABASHKA_PODS_DIR" (str (fs/path (:root *dirs*) "pods"))
          "TERM" "dumb"}
         extra))

(defn with-temp-root
  "Fixture: a temporary root (with an empty pod repository: a clj-kondo found there would hide
   what the tests check) for the duration of one test."
  [t]
  (let [root (fs/create-temp-dir {:prefix "formwork-it-"})]
    (binding [*dirs* {:root (str root)}]
      (try (t) (finally (fs/delete-tree root))))))

(defn fw
  "Runs formwork in `dir`. Returns {:exit :out}."
  [dir args & [{:keys [in] :as opts}]]
  (let [r @(apply p/process {:dir (str dir) :out :string :err :out :in (or in "") :env (env opts)}
                 launcher args)]
    {:exit (:exit r) :out (str/trim (:out r))}))

(defn project!
  "A project directory under the test's temporary root with the given files."
  [name files]
  (let [dir (fs/path (:root *dirs*) name)]
    (doseq [[rel content] files]
      (fs/create-dirs (fs/parent (fs/path dir rel)))
      (spit (str (fs/path dir rel)) content))
    (fs/create-dirs dir)
    (str dir)))

(defn hook [dir event & [opts]]
  (let [r (fw dir ["hook"] (assoc opts :in (json/generate-string (merge {:cwd (str dir)} event))))]
    (assoc r :json (when (str/starts-with? (:out r) "{") (json/parse-string (:out r) true)))))

(defn settings [dir & [opts]]
  (:settings (json/parse-string (:out (fw dir ["config" "--json"] opts)) true)))

(def bb-project
  {"bb.edn" "{:paths [\"src\"]\n :tasks {test {:extra-paths [\"test\"]\n               :task (do (require 'demo.core-test) (clojure.test/run-tests 'demo.core-test))}}}\n"
   "src/demo/core.clj" "(ns demo.core)\n\n(defn add [a b]\n  (+ a b))\n"
   "test/demo/core_test.clj" "(ns demo.core-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.core :as c]))\n\n(deftest add-test\n  (is (= 4 (c/add 2 2))))\n"})

