(ns formwork.integration-test
  "End-to-end tests: real projects in temporary directories, the real `bin/formwork` launcher
   as a separate process, and (unless a test says otherwise) a PATH without Java or the
   Clojure CLI. Run with `bb test:integration`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [formwork.support :as support :refer [*dirs* bb-project env fw hook launcher project! settings with-temp-root]]))

(use-fixtures :each with-temp-root)

;; ------------------------------------------------------------------ runtimes

(deftest babashka-project-without-java
  (let [dir (project! "bbproj" bb-project)]
    (testing "doctor: Babashka runtime, the project's own test task"
      (let [{:keys [out]} (fw dir ["doctor"])]
        (is (str/includes? out "Runtime: Babashka"))
        (is (str/includes? out "--init"))
        (is (str/includes? out "Source: project"))
        (is (str/includes? out "Status: ready"))))
    (testing "tests run without Java, through the project's task"
      (let [{:keys [exit out]} (fw dir ["test"])]
        (is (= 0 exit))
        (is (str/includes? out "all passed"))))
    (testing "a failure, and an infinite sequence in it printed with limits"
      (spit (str (fs/path dir "test/demo/core_test.clj"))
            "(ns demo.core-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.core :as c]))\n\n(deftest add-test\n  (is (= 5 (c/add 2 2))))\n\n(deftest lazy-test\n  (is (= [1 2] (range))))\n")
      (let [{:keys [exit out]} (fw dir ["test"])]
        (is (= 1 exit))
        (is (str/includes? out "FAIL in (add-test) (test/demo/core_test.clj:5)") "paths relative to the project")
        (is (str/includes? out "98 99 ..."))))
    (testing "single tests are selected with formwork's runner"
      (let [{:keys [out]} (fw dir ["test" "demo.core-test/lazy-test"])]
        (is (str/includes? out "Ran 1 tests"))))
    (testing "a persistent REPL in Babashka, with reload"
      (is (str/includes? (:out (fw dir ["eval" "(require '[demo.core :as c]) (c/add 1 2)"])) "=> 3"))
      (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (* a b))\n")
      (let [{:keys [out]} (fw dir ["eval" "(c/add 3 3)"])]
        (is (str/includes? out ";; reloaded demo.core"))
        (is (str/includes? out "=> 9")))
      (fw dir ["repl-stop"]))
    (testing "delimiter repair"
      (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (* a b)\n")
      (let [{:keys [out]} (fw dir ["after-edit" "src/demo/core.clj"])]
        (is (str/includes? out "line 4: added `)`"))))))

(deftest jvm-project-without-java
  (let [dir (project! "jvmproj" {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"] :main-opts [\"-m\" \"cognitect.test-runner\"]}}}\n"
                                 "src/app/core.clj" "(ns app.core)\n\n(defn f [x]\n  (inc x))\n"})]
    (testing "running code needs the JVM: said plainly, nothing else breaks"
      (let [{:keys [exit out]} (fw dir ["test"])]
        (is (= 1 exit))
        (is (str/includes? out "needs the Clojure CLI and a JDK")))
      (is (str/includes? (:out (fw dir ["doctor"])) "unavailable:"))
      (is (= "" (:out (fw dir ["verify"]))) "automatic verification has nothing to say")
      (spit (str (fs/path dir "src/app/core.clj")) "(ns app.core)\n\n(defn f [x]\n  (inc x)\n")
      (is (str/includes? (:out (fw dir ["after-edit" "src/app/core.clj"])) "added `)`")))
    (testing "Babashka is never used in place of the JVM"
      (is (not (str/includes? (:out (fw dir ["doctor"])) "Runtime: Babashka"))))))

(deftest jvm-project-with-java
  (if-not (and (fs/which "java") (fs/which "clojure"))
    (println "skipped: needs `java` and `clojure` on the PATH")
    (let [dir (project! "jvmrun" {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"] :main-opts [\"-e\" \"(require 'app.core-test) (clojure.test/run-tests 'app.core-test)\"]}}}\n"
                                  "src/app/core.clj" "(ns app.core)\n\n(defn f [x]\n  (inc x))\n"
                                  "test/app/core_test.clj" "(ns app.core-test\n  (:require [clojure.test :refer [deftest is]]\n            [app.core :as c]))\n\n(deftest f-test\n  (is (= 2 (c/f 1))))\n"})
          {:keys [exit out]} (fw dir ["test"] {:java? true})]
      (is (= 0 exit) out)
      (is (str/includes? out "all passed")))))

(deftest jvm-project-with-a-jdk-but-no-clojure-cli
  (if-let [java (fs/which "java")]
    (let [bin (fs/path (:root *dirs*) "jdk-only")
          dir (project! "jvmhalf" {"deps.edn" "{:paths [\"src\"]}\n"
                                   "src/app/core.clj" "(ns app.core)\n"})]
      (fs/create-dirs bin)
      (fs/create-sym-link (fs/path bin "java") java)
      (let [{:keys [exit out]} (fw dir ["test"] {:path-prefix (str bin)})]
        (is (= 1 exit))
        (is (str/includes? out "a JDK, and no `clojure` was found.") out)))
    (println "skipped: no java")))

(deftest mixed-babashka-and-jvm
  (let [dir (project! "mixed" {"deps.edn" "{:paths [\"src\"]}\n"
                               "bb.edn" "{:tasks {test (shell \"clojure -M:test\")}}\n"
                               "src/app/core.clj" "(ns app.core)\n"})
        {:keys [out]} (fw dir ["doctor"])]
    (is (str/includes? out "Runtime: JVM Clojure — deps.edn; bb.edn tasks are used as commands"))
    (is (str/includes? out "--init"))
    (is (str/includes? out "test") "the bb task is the project's test command")))

;; ------------------------------------------------------------------ linting

(deftest project-lint-configuration
  (let [dir (project! "linted" {"deps.edn" "{:paths [\"src\"]}\n"
                                ".clj-kondo/config.edn" "{:lint-as {app.macros/defthing clojure.core/def}\n :linters {:unresolved-var {:level :error} :unused-binding {:level :off}}}\n"
                                "src/app/core.clj" "(ns app.core (:require [clojure.string :as str]))\n"})]
    (fw dir ["snapshot"])
    (spit (str (fs/path dir "src/app/core.clj"))
          "(ns app.core (:require [clojure.string :as str] [app.macros :refer [defthing]]))\n\n(defthing x 1)\n\n(defn g [unused] (str/upper x))\n")
    (let [{:keys [out]} (fw dir ["after-edit" "src/app/core.clj"])]
      (is (str/includes? out "error: Unresolved var: str/upper") "the project's level")
      (is (not (str/includes? out "unused binding")) "a linter the project switched off")
      (is (not (str/includes? out "Unresolved symbol: x")) "the project's :lint-as"))
    (is (str/includes? (:out (fw dir ["doctor"])) "Config: .clj-kondo/config.edn"))))

(deftest default-lint-configuration
  (let [dir (project! "plain" {"bb.edn" "{:paths [\"src\"]}\n" "src/a.clj" "(ns a)\n"})]
    (is (str/includes? (:out (fw dir ["doctor"])) "none (clj-kondo's defaults)"))
    (fw dir ["snapshot"])
    (spit (str (fs/path dir "src/a.clj")) "(ns a (:require [clojure.string :as str]))\n\n(defn f [] (str/upper \"x\"))\n")
    (is (str/includes? (:out (fw dir ["after-edit" "src/a.clj"])) "error: Unresolved var: str/upper")
        "it will not compile: an error, whatever clj-kondo's level")
    (spit (str (fs/path dir "src/a.clj")) "(ns a (:require [clojure.string :as str]))\n\n(defn f [] (str/upper \"x\"))\n\n(defn g [] (do 1))\n")
    (is (not (str/includes? (:out (fw dir ["after-edit" "src/a.clj"])) "redundant do")) "style is not pushed by default")
    (testing ".formwork.edn selects by level instead"
      (spit (str (fs/path dir ".formwork.edn")) "{:lint {:report #{:error :warning}}}\n")
      (spit (str (fs/path dir "src/a.clj")) "(ns a (:require [clojure.string :as str]))\n\n(defn f [] (str/upper \"x\"))\n\n(defn g [] (do 1))\n\n(defn g2 [] (do 2))\n")
      (is (str/includes? (:out (fw dir ["after-edit" "src/a.clj"])) "warning: redundant do") "a second one: new"))
    (testing ".formwork.edn switches diagnostics off"
      (spit (str (fs/path dir ".formwork.edn")) "{:lint {:enabled false}}\n")
      (spit (str (fs/path dir "src/a.clj")) "(ns a)\n\n(defn h [] (nope))\n")
      (is (= "" (:out (fw dir ["after-edit" "src/a.clj"])))))))

(deftest linter-switched-off
  (let [dir (project! "nolint" {"bb.edn" "{:paths [\"src\"]}\n" "src/a.clj" "(ns a)\n"})
        opts {:extra {"FORMWORK_CLJ_KONDO" "none"}}]
    (spit (str (fs/path dir "src/a.clj")) "(ns a)\n\n(defn f []\n  (undefined 1)\n")
    (let [{:keys [out]} (fw dir ["after-edit" "src/a.clj"] opts)]
      (is (str/includes? out "added `)`") "repair works without a linter")
      (is (not (str/includes? out "Unresolved"))))
    (is (str/includes? (:out (fw dir ["doctor"] opts)) "Incremental diagnostics: disabled"))))

(deftest commands-report-only-what-is-new-since-the-session-began
  (let [odd "(ns demo.core)\n\n(defn add [a b unused]\n  (cond\n    (pos? a) b)\n    :else a)\n"
        tidy "(ns demo.core)\n\n(defn add [a b unused]\n  (cond\n    (pos? a) b)\n  :else a)\n"
        dir (project! "since-start" (assoc bb-project "src/demo/core.clj" odd))
        f (str (fs/path dir "src/demo/core.clj"))]
    (hook dir {:hook_event_name "SessionStart"})
    (testing "a command reformats the file: nothing new"
      (spit f tidy)
      (is (= "" (:out (fw dir ["after-command"])))))
    (testing "another puts it back as the session found it: nothing new either"
      (spit f odd)
      (is (= "" (:out (fw dir ["after-command"]))) "the misindentation and the unused binding were there at the start"))
    (testing "what a command does introduce is reported, with the file it is in, in a file it created too"
      (spit (str (fs/path dir "src/demo/other.clj")) "(ns demo.other)\n\n(defn h [y]\n  (let [z y]\n    z)\n    y)\n")
      (spit (str (fs/path dir "src/demo/made.clj")) "(ns demo.made)\n\n(defn f []\n  (g))\n")
      (let [out (:out (fw dir ["after-command"]))]
        (is (str/includes? out "Check the nesting in src/demo/other.clj — "))
        (is (str/includes? out "Unresolved symbol: g"))))))

;; ------------------------------------------------------------------ what an edit breaks elsewhere

(def ^:private two-files
  {"deps.edn" "{:paths [\"src\"]}\n"
   "src/app/a.clj" "(ns app.a)\n\n(defn total [xs]\n  (reduce + xs))\n"
   "src/app/b.clj" "(ns app.b\n  (:require [app.a :as a]))\n\n(defn report [xs]\n  (str \"total: \" (a/total xs)))\n"})

(defn- rewrite! [dir path & replacements]
  (let [f (str (fs/path dir path))]
    (spit f (reduce (fn [t [from to]] (str/replace t from to)) (slurp f) (partition 2 replacements)))))

(deftest callers-an-edit-breaks
  (let [dir (project! "callers" two-files)
        edited #(:out (fw dir ["after-edit" %]))]
    (fw dir ["snapshot"])
    (testing "another arity: the callers in other files are named, once"
      (rewrite! dir "src/app/a.clj" "[xs]" "[xs currency]" "(reduce + xs)" "[currency (reduce + xs)]")
      (is (= (str "clj-kondo found 1 new problem in other files, caused by the change to src/app/a.clj:\n"
                  "  src/app/b.clj:5:18 error: app.a/total is called with 1 arg but expects 2")
             (edited "src/app/a.clj")))
      (rewrite! dir "src/app/a.clj" "[currency (" "[(str currency) (")
      (is (= "" (edited "src/app/a.clj")) "a later change that breaks nothing"))
    (testing "back to what the session started with"
      (spit (str (fs/path dir "src/app/a.clj")) (get two-files "src/app/a.clj"))
      (is (= "" (edited "src/app/a.clj"))))
    (testing "an arity more breaks nobody"
      (rewrite! dir "src/app/a.clj" "[xs]\n  (reduce + xs)" "([xs] (total xs 0))\n  ([xs start] (reduce + start xs))")
      (is (= "" (edited "src/app/a.clj"))))
    (testing "a new name, then the caller follows"
      (rewrite! dir "src/app/a.clj" "total" "sum-of")
      (is (str/includes? (edited "src/app/a.clj") "src/app/b.clj:5:19 error: Unresolved var: a/total"))
      (rewrite! dir "src/app/b.clj" "a/total" "a/sum-of")
      (is (= "" (edited "src/app/b.clj"))))
    (testing "the edit that mends an unreadable file is compared with the last text that read"
      (spit (str (fs/path dir "src/app/a.clj")) "(ns app.a)\n\n(defn sum-of [xs c] \"x)\n")
      (is (str/includes? (edited "src/app/a.clj") "does not read as Clojure"))
      (spit (str (fs/path dir "src/app/a.clj")) "(ns app.a)\n\n(defn other [xs] xs)\n")
      (rewrite! dir "src/app/b.clj" "a/sum-of" "a/total")
      (is (str/includes? (edited "src/app/a.clj") "src/app/b.clj:5:19 error: Unresolved var: a/total")))
    (testing "a caller written first, then the file it calls"
      (spit (str (fs/path dir "src/app/d.clj")) "(ns app.d\n  (:require [app.c :as c]))\n\n(defn f []\n  (c/later 1))\n")
      (is (= "" (edited "src/app/d.clj")))
      (spit (str (fs/path dir "src/app/c.clj")) "(ns app.c)\n\n(defn later [x y]\n  [x y])\n")
      (is (str/includes? (edited "src/app/c.clj") "src/app/d.clj:5:3 error: app.c/later is called with 1 arg but expects 2")))
    (testing "with the linter off, nothing"
      (spit (str (fs/path dir ".formwork.edn")) "{:lint {:enabled false}}\n")
      (spit (str (fs/path dir "src/app/a.clj")) (get two-files "src/app/a.clj"))
      (edited "src/app/a.clj")
      (rewrite! dir "src/app/a.clj" "[xs]" "[xs y]")
      (is (= "" (edited "src/app/a.clj"))))))

(deftest callers-a-form-edit-breaks
  (let [dir (project! "callers-form" two-files)]
    (fw dir ["snapshot"])
    (is (str/includes? (:out (fw dir ["replace-form" "src/app/a.clj" "total"] {:in "(defn total [xs y]\n  [xs y])"}))
                       "caused by the change to src/app/a.clj:\n  src/app/b.clj:5:18 error: app.a/total is called with 1 arg but expects 2"))))

(deftest a-command-that-changes-several-files
  ;; the file that uses the var comes before or after the one that defines it
  (doseq [[definer user] [["a" "b"] ["z" "b"]]
          :let [def-file (str "src/app/" definer ".clj")
                dir (project! (str "several-" definer)
                              {"deps.edn" "{:paths [\"src\"]}\n"
                               def-file (str/replace (get two-files "src/app/a.clj") "app.a" (str "app." definer))
                               "src/app/b.clj" (str/replace (get two-files "src/app/b.clj") "app.a" (str "app." definer))})
                command #(:out (fw dir ["after-command"]))]]
    (fw dir ["snapshot"])
    (testing (str definer " used by " user)
      (testing "a rename in all files at once is no problem"
        (rewrite! dir def-file "total" "sum-of")
        (rewrite! dir "src/app/b.clj" "a/total" "a/sum-of")
        (is (= "" (command))))
      (testing "a rename that forgot the caller"
        (rewrite! dir def-file "sum-of" "sum-all")
        (is (= (str "clj-kondo found 1 new problem in other files, caused by the change to " def-file ":\n"
                    "  src/app/b.clj:5:19 error: Unresolved var: a/sum-of")
               (command))))
      (testing "both files change, and the caller is still wrong: said once"
        (rewrite! dir def-file "sum-all [xs]" "sum-of [xs y]" "(reduce + xs)" "[y (reduce + xs)]")
        (rewrite! dir "src/app/b.clj" "total: " "sum: ")
        (is (= 1 (count (re-seq #"src/app/b.clj" (command)))))))))

(deftest callers-in-a-module-of-a-monorepo
  (let [module (fn [m] (into {} (for [[p t] two-files] [(str "modules/" m "/" p) t])))
        repo (project! "callers-mono" (merge {"bb.edn" "{:tasks {test (shell \"true\")}}\n"} (module "one") (module "two")))]
    (fs/create-dirs (fs/path repo ".git"))
    (fw repo ["snapshot"])
    (rewrite! repo "modules/one/src/app/a.clj" "[xs]" "[xs y]" "(reduce + xs)" "[y (reduce + xs)]")
    (testing "the module's own files, with paths from where the session is"
      (is (= (str "clj-kondo found 1 new problem in other files, caused by the change to modules/one/src/app/a.clj:\n"
                  "  modules/one/src/app/b.clj:5:18 error: app.a/total is called with 1 arg but expects 2")
             (:out (fw repo ["after-edit" "modules/one/src/app/a.clj"])))))))

;; ------------------------------------------------------------------ formatting

(def messy "(defn   scale [xs   k]\n(map (fn [x]\n(* x k))   xs))\n")

(defn- formatted-project [name files]
  (let [dir (project! name (merge {"bb.edn" "{:paths [\"src\"]}\n"
                                   "src/a.clj" "(ns a)\n\n(def   keep-me   1)\n"}
                                  files))]
    (fw dir ["snapshot"])
    (spit (str (fs/path dir "src/a.clj")) (str "(ns a)\n\n(def   keep-me   1)\n\n" messy))
    dir))

(deftest formatting-default-cljfmt
  (let [dir (formatted-project "fmt-default" {})
        {:keys [out]} (fw dir ["format"])
        text (slurp (str (fs/path dir "src/a.clj")))]
    (is (str/includes? out "cljfmt (standard settings)"))
    (is (str/includes? out "formatted 1 form (lines 5–7)"))
    (is (str/includes? text "(def   keep-me   1)") "an unchanged form keeps its bytes")
    (is (str/includes? text "(defn   scale [xs   k]\n  (map (fn [x]\n         (* x k))   xs))") "standard settings: indentation only")
    (testing "idempotent"
      (is (= "Already formatted: nothing changed." (:out (fw dir ["format"]))))
      (is (= text (slurp (str (fs/path dir "src/a.clj"))))))))

(deftest formatting-project-cljfmt
  (let [dir (formatted-project "fmt-cljfmt" {".cljfmt.edn" "{:remove-multiple-non-indenting-spaces? true}\n"})
        {:keys [out]} (fw dir ["format"])
        text (slurp (str (fs/path dir "src/a.clj")))]
    (is (str/includes? out "cljfmt (.cljfmt.edn)"))
    (is (str/includes? text "(defn scale [xs k]") "the project's rule")
    (is (str/includes? text "(def   keep-me   1)") "only the changed form")))

(deftest formatting-project-zprint
  (let [dir (formatted-project "fmt-zprint" {".zprintrc" "{:width 30}\n"})
        {:keys [out]} (fw dir ["format"])
        text (slurp (str (fs/path dir "src/a.clj")))]
    (is (str/includes? out "zprint (.zprintrc)"))
    (is (str/includes? text "(defn scale\n") "zprint's layout at the project's width")
    (is (str/includes? text "(def   keep-me   1)"))))

(deftest several-formatters
  (testing "no command decides: cljfmt by rule, reported"
    (let [dir (project! "two-fmt" {"bb.edn" "{}\n" ".cljfmt.edn" "{}\n" ".zprintrc" "{}\n"})
          {:keys [out]} (fw dir ["doctor"])]
      (is (str/includes? out "Formatter: cljfmt"))
      (is (str/includes? out "Decided by rule:"))))
  (testing "the project's formatting command decides"
    (let [dir (project! "two-fmt-cmd" {"bb.edn" "{:tasks {fmt (shell \"zprint -w src\")}}\n" ".cljfmt.edn" "{}\n" ".zprintrc" "{}\n"})
          {:keys [out]} (fw dir ["doctor"])]
      (is (str/includes? out "Formatter: zprint"))
      (is (str/includes? out "Command: bb fmt"))
      (is (not (str/includes? out "Decided by rule:"))))))

(deftest formatting-changes-layout-only
  (let [dir (project! "fmt-guard" {"bb.edn" "{:paths [\"src\"]}\n"
                                   ".cljfmt.edn" "{:sort-ns-references? true}\n"
                                   "src/a.clj" "(ns a)\n"})]
    (fw dir ["snapshot"])
    (spit (str (fs/path dir "src/a.clj")) "(ns a\n  (:require [clojure.string :as str]\n            [clojure.set :as set]))\n")
    (let [{:keys [out]} (fw dir ["format"])]
      (is (str/includes? out "would change more than layout") "reordering requires is not layout")
      (is (str/includes? (slurp (str (fs/path dir "src/a.clj"))) "[clojure.string :as str]\n            [clojure.set")))))

(deftest formatting-and-exact-text-edits
  (testing "automatic formatting is off by default: an edit is left as the agent wrote it"
    (let [dir (formatted-project "fmt-auto-off" {})]
      (hook dir {:hook_event_name "SessionStart"})
      (spit (str (fs/path dir "src/a.clj")) (str "(ns a)\n\n(def   keep-me   1)\n\n" messy))
      (hook dir {:hook_event_name "PostToolUse" :tool_name "Write" :tool_input {:file_path "src/a.clj"}})
      (is (str/includes? (slurp (str (fs/path dir "src/a.clj"))) messy))))
  (testing "when switched on, the note names the lines, because an exact-text edit of them would now fail"
    (let [dir (formatted-project "fmt-auto-edit" {".formwork.edn" "{:format {:auto :edit}}\n"})
          r (hook dir {:hook_event_name "PostToolUse" :tool_name "Write" :tool_input {:file_path "src/a.clj"}})
          context (get-in r [:json :hookSpecificOutput :additionalContext])]
      (is (str/includes? (str context) "formatted 1 form (lines 5–7)"))
      (is (str/includes? (str context) "Re-read these lines before an exact-text edit"))
      (is (not (str/includes? (slurp (str (fs/path dir "src/a.clj"))) messy))))))

(deftest formatter-unavailable
  (let [dir (formatted-project "fmt-none" {})
        opts {:extra {"FORMWORK_FORMATTER" "none"}}
        {:keys [exit out]} (fw dir ["format"] opts)]
    (is (= 1 exit))
    (is (str/includes? out "switched off"))
    (is (str/includes? (:out (fw dir ["after-edit" "src/a.clj"] opts)) "") "everything else still works")))

(deftest formatter-installations
  (let [bin (str (fs/path (:root *dirs*) "fmt-bin"))
        _ (support/formatter-stand-in! bin "zprint" {:version-flag "-v" :version-line "zprint-9.9.1" :version-err? true :indent 3})
        on-path {:path-prefix bin}
        a #(slurp (str (fs/path % "src/a.clj")))
        by-program "(defn   scale [xs   k]\n   (map (fn [x]\n   (* x k))   xs))"]
    (testing "the formatter's program on the PATH formats, with the project's options, and doctor names it"
      (let [dir (formatted-project "inst-path" {".zprintrc" "{:width 30}\n"})
            doctor (:out (fw dir ["doctor"] on-path))
            {:keys [out]} (fw dir ["format"] on-path)]
        (is (str/includes? doctor (str "Installation: the zprint on the PATH: " bin "/zprint (version 9.9.1)")))
        (is (str/includes? out "With zprint (.zprintrc), the zprint program on the PATH:"))
        (is (str/includes? out "src/a.clj: formatted 1 form (lines 5–7)"))
        (is (str/includes? (a dir) by-program))
        (is (= "{:width 30}\n" (slurp (str (fs/path bin "zprint.args")))))))
    (testing ":format {:executable false} and FORMWORK_FORMAT_EXECUTABLE=none: formwork's own library"
      (let [dir (formatted-project "inst-off" {".zprintrc" "{:width 30}\n" ".formwork.edn" "{:format {:executable false}}\n"})]
        (is (str/includes? (:out (fw dir ["doctor"] on-path)) "Installation: zprint/zprint 1.3.0, formwork's own")))
      (let [dir (formatted-project "inst-env" {".zprintrc" "{:width 30}\n"})
            opts (assoc on-path :extra {"FORMWORK_FORMAT_EXECUTABLE" "none"})]
        (is (str/includes? (:out (fw dir ["doctor"] opts)) "Installation: zprint/zprint 1.3.0, formwork's own"))
        (fw dir ["format"] opts)
        (is (str/includes? (a dir) "(defn scale\n") "zprint's own layout, not the stand-in's")))
    (testing "a program named in .formwork.edn runs only once the file is trusted"
      (let [own (str (fs/path (:root *dirs*) "own-bin"))
            _ (support/formatter-stand-in! own "zprint" {:version-flag "-v" :version-line "zprint-0.0.7" :version-err? true :indent 5})
            dir (formatted-project "inst-configured" {".zprintrc" "{}\n"
                                                      ".formwork.edn" "{:format {:executable [\"tools/zprint\"]}}\n"})
            _ (fs/create-dirs (fs/path dir "tools"))
            _ (fs/copy (fs/path own "zprint") (fs/path dir "tools/zprint"))
            doctor (:out (fw dir ["doctor"] on-path))]
        (is (str/includes? doctor "Program [\"tools/zprint\"] in .formwork.edn: ignored until you trust that file"))
        (is (str/includes? doctor "Installation: the zprint on the PATH") "until then, the next installation")
        (is (= {:value nil :source "default"} (:format/executable (settings dir on-path))) "not applied")
        (let [other (project! "inst-notice" {"bb.edn" "{}\n" ".formwork.edn" "{:format {:executable [\"tools/zprint\"]}}\n"})
              start (hook other {:hook_event_name "SessionStart"} on-path)]
          (is (str/includes? (str (get-in start [:json :systemMessage])) "names a formatter program")))
        (is (str/includes? (:out (fw dir ["trust"])) "  format/executable = [\"tools/zprint\"] (formwork)"))
        (let [doctor (:out (fw dir ["doctor"] on-path))]
          ;; the program's real path: on macOS the temporary directory is reached through a link
          (is (str/includes? doctor (str "Installation: `tools/zprint` (.formwork.edn): " (fs/canonicalize dir)
                                         "/tools/zprint (version 0.0.7)")))
          (is (not (str/includes? doctor "ignored until you trust"))))
        (fw dir ["format"] on-path)
        (is (str/includes? (a dir) "(defn   scale [xs   k]\n     (map") "the configured program, not the one on the PATH")))
    (testing "a version the project declares comes before a program on the PATH, and is never fetched by itself"
      (let [dir (formatted-project "inst-declared" {".zprintrc" "{}\n"
                                                    "deps.edn" "{:aliases {:fmt {:extra-deps {zprint/zprint {:mvn/version \"0.0.1-test\"}}}}}\n"})
            doctor (:out (fw dir ["doctor"] on-path))
            {:keys [exit out]} (fw dir ["format"] on-path)]
        (is (str/includes? doctor "Installation: zprint/zprint 0.0.1-test, declared in deps.edn alias :fmt, as a library in formwork"))
        (is (str/includes? doctor "The zprint library the project declares (deps.edn alias :fmt) is not installed: run `formwork setup`"))
        (is (= 1 exit))
        (is (str/includes? out "zprint/zprint 0.0.1-test, from Clojars"))
        (is (str/includes? (a dir) messy) "nothing formatted")
        (is (not (fs/exists? (fs/path (System/getProperty "user.home") ".m2" "repository" "zprint" "zprint" "0.0.1-test"))))))))

;; ------------------------------------------------------------------ verification

(deftest project-test-commands
  (let [ok "bb -e '(println \"Ran 3 tests containing 3 assertions.\") (println \"0 failures, 0 errors.\")'"]
    (testing "a Makefile target"
      (let [dir (project! "make" {"bb.edn" "{:paths [\"src\"]}\n" "src/a.clj" "(ns a)\n"
                                  "Makefile" (str "test:\n\t" ok "\n")})]
        (is (str/includes? (:out (fw dir ["doctor"])) "Command: make test"))
        (is (str/includes? (:out (fw dir ["test"])) "Ran 3 tests containing 3 assertions: all passed."))))
    (testing ".formwork.edn wins over the project's tooling"
      (let [dir (project! "explicit" {"bb.edn" "{:paths [\"src\"]}\n" "src/a.clj" "(ns a)\n"
                                      "Makefile" "test:\n\tfalse\n"
                                      ".formwork.edn" "{:test {:command [\"bb\" \"-e\" \"(println \\\"Ran 1 tests containing 1 assertions.\\\") (println \\\"0 failures, 0 errors.\\\")\"]}}\n"})
            {:keys [out]} (fw dir ["doctor"])]
        (is (str/includes? out "Source: formwork"))
        (is (str/includes? (:out (fw dir ["test"])) "Ran 1 tests"))))
    (testing "a runner without a clojure.test summary is judged by its exit status"
      (let [dir (project! "exit" {"bb.edn" "{:paths [\"src\"]}\n" "src/a.clj" "(ns a)\n" "Makefile" "test:\n\ttrue\n"})]
        (is (str/includes? (:out (fw dir ["test"])) "The test command succeeded"))))))

(deftest automatic-verification
  (let [dir (project! "auto" bb-project)]
    (hook dir {:hook_event_name "SessionStart"})
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (- a b))\n")
    (testing "off by default (the research's recommended configuration)"
      (is (nil? (:json (hook dir {:hook_event_name "PostToolBatch"})))))
    (testing "on when configured: the tests run once, and the result says what is new"
      (let [r (hook dir {:hook_event_name "PostToolBatch"} {:extra {"FORMWORK_VERIFY" "batch"}})
            context (get-in r [:json :hookSpecificOutput :additionalContext])]
        (is (str/includes? (str context) "Tests were run automatically"))
        (is (str/includes? (str context) "add-test"))))
    (testing "a run the agent has already seen is not repeated"
      (is (nil? (:json (hook dir {:hook_event_name "PostToolBatch"} {:extra {"FORMWORK_VERIFY" "batch"}})))))
    (testing "Stop: a changed file that does not read keeps the agent working, even with verification off"
      (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (- a b)\n\n(def x \"unterminated)\n")
      (let [r (hook dir {:hook_event_name "Stop"})]
        (is (= "block" (get-in r [:json :decision])))))))

;; ------------------------------------------------------------------ monorepos

(deftest monorepo-modules
  (let [repo (project! "mono" {"bb.edn" "{:tasks {test (shell \"true\")}}\n"
                               "modules/a/bb.edn" "{:paths [\"src\"] :tasks {test {:extra-paths [\"test\"] :task (do (require 'a.core-test) (clojure.test/run-tests 'a.core-test))}}}\n"
                               "modules/a/.clj-kondo/config.edn" "{:linters {:unused-binding {:level :error}}}\n"
                               "modules/a/src/a/core.clj" "(ns a.core)\n\n(defn f [x]\n  x)\n"
                               "modules/a/test/a/core_test.clj" "(ns a.core-test\n  (:require [clojure.test :refer [deftest is]]\n            [a.core :as c]))\n\n(deftest f-test\n  (is (= 1 (c/f 1))))\n"
                               "modules/b/bb.edn" "{:paths [\"src\"]}\n"
                               "modules/b/src/b/core.clj" "(ns b.core)\n"})]
    (fs/create-dirs (fs/path repo ".git"))
    (testing "configuration is resolved per module"
      (let [{:keys [out]} (fw (fs/path repo "modules/a") ["doctor"])]
        (is (str/includes? out "Root: "))
        (is (str/includes? out "(module of"))
        (is (str/includes? out "Config: .clj-kondo/config.edn"))))
    (testing "a file is checked with its own module's lint configuration"
      (fw repo ["snapshot"])
      (spit (str (fs/path repo "modules/a/src/a/core.clj")) "(ns a.core)\n\n(defn f [x y]\n  x)\n")
      (spit (str (fs/path repo "modules/b/src/b/core.clj")) "(ns b.core)\n\n(defn g [x y]\n  x)\n")
      (is (str/includes? (:out (fw repo ["after-edit" "modules/a/src/a/core.clj"])) "error: unused binding y"))
      (is (str/includes? (:out (fw repo ["after-edit" "modules/b/src/b/core.clj"])) "warning: unused binding y")))
    (testing "verification runs the tests of the modules that changed, each with its own command"
      (let [{:keys [out]} (fw repo ["verify"])]
        (is (str/includes? out "[modules/a]"))
        (is (str/includes? out "ArityException") "module a's own tests, which the edit broke")
        (is (str/includes? out "modules/a/src/a/core.clj:3:1"))))))

(def ^:private old-warnings
  "A file with two clj-kondo warnings from before the session."
  "(ns app.core\n  (:require [clojure.string :as str]))\n\n(defn old-thing [x]\n  (let [unused 1]\n    (inc x)))\n")

(deftest monorepo-root-without-a-project-file
  (let [repo (project! "monoroot" {"app/deps.edn" "{:paths [\"src\"]}\n"
                                   "app/.clj-kondo/config.edn" "{:linters {:unused-binding {:level :error}}}\n"
                                   "app/src/app/core.clj" old-warnings
                                   "libs/util/bb.edn" "{:paths [\"src\"]}\n"
                                   "libs/util/src/util/text.clj" "(ns util.text)\n"
                                   "README.md" "# a monorepo\n"})
        core (str (fs/path repo "app/src/app/core.clj"))
        post (fn [tool input] (hook repo {:hook_event_name "PostToolUse" :tool_name tool :tool_input input}))]
    (fs/create-dirs (fs/path repo ".git"))
    (testing "what an adapter asks first: not a project, but projects below it"
      (let [c (json/parse-string (:out (fw repo ["config" "--json"])) true)]
        (is (false? (:clojure-project c)))
        (is (= ["app" "libs/util"] (:modules c)))
      (is (str/includes? (:out (fw repo ["doctor"])) "Status: active (monorepo root)"))))
    (testing "session start takes the root on"
      (is (= 0 (:exit (hook repo {:hook_event_name "SessionStart"}))))
      (is (seq (fs/glob (fs/path (:root *dirs*) "cache" "formwork") "monoroot-*/files.edn"))))
    (testing "an edit: the warnings from before the session are not new"
      (spit core "\n(defn new-thing [y]\n  (* 2 y))\n" :append true)
      (is (= "" (:out (post "Edit" {:file_path "app/src/app/core.clj"})))))
    (testing "a shell command: its changes are found, checked with their module's configuration, named from the root"
      (spit core "\n(defn third [z]\n  (let [w 2]\n    z))\n" :append true)
      (let [{:keys [out]} (post "Bash" {:command "sed -i ..."})]
        (is (str/includes? out "app/src/app/core.clj"))
        (is (str/includes? out "error: unused binding w") "app's own clj-kondo configuration")
        (is (not (str/includes? out "unused binding unused")))))
    (testing "a tool of an MCP server is a command, whatever path it was given"
      (spit core "\n(defn fourth [v]\n  (let [q 2]\n    v))\n" :append true)
      (is (str/includes? (:out (post "mcp__db__migrate" {:path "README.md"})) "unused binding q")))
    (testing "stopping with a changed file that does not read keeps the agent working, once"
      (spit core "(defn broken [x]\n  \"unfinished)\n" :append true)
      (let [{:keys [json]} (hook repo {:hook_event_name "Stop"})]
        (is (= "block" (:decision json)))
        (is (str/includes? (:reason json) "app/src/app/core.clj does not read as Clojure")))
      (is (= "" (:out (hook repo {:hook_event_name "Stop" :stop_hook_active true})))))))

(deftest monorepo-root-verifies-its-modules
  ;; found in a real Claude Code session at a monorepo root: the hooks verified only the root,
  ;; which has no tests, so automatic verification never ran
  (let [repo (project! "monoverify" {"app/deps.edn" "{:paths [\"src\"]}\n"
                                     "app/src/app/core.clj" "(ns app.core)\n"
                                     "lib/bb.edn" "{:paths [\"src\"]\n :tasks {test {:extra-paths [\"test\"]\n               :task (do (require 'lib.util-test) (let [{:keys [fail error]} (clojure.test/run-tests 'lib.util-test)] (System/exit (if (pos? (+ fail error)) 1 0))))}}}\n"
                                     "lib/src/lib/util.clj" "(ns lib.util)\n\n(defn twice [x]\n  (* 2 x))\n"
                                     "lib/test/lib/util_test.clj" "(ns lib.util-test\n  (:require [clojure.test :refer [deftest is]]\n            [lib.util :as u]))\n\n(deftest twice-test\n  (is (= 4 (u/twice 2))))\n"})
        verify-on {:extra {"FORMWORK_VERIFY" "batch"}}
        util (str (fs/path repo "lib/src/lib/util.clj"))]
    (fs/create-dirs (fs/path repo ".git"))
    (hook repo {:hook_event_name "SessionStart"} verify-on)
    (spit util "(ns lib.util)\n\n(defn twice [x]\n  (* 3 x))\n")
    (hook repo {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path util}} verify-on)
    (testing "after the batch: the changed module's tests, named from the root"
      (let [out (str (get-in (hook repo {:hook_event_name "PostToolBatch"} verify-on)
                             [:json :hookSpecificOutput :additionalContext]))]
        (is (str/includes? out "[lib] Tests were run automatically") out)
        (is (str/includes? out "twice-test"))))
    (testing "at Stop: kept working while they fail"
      (spit util "(ns lib.util)\n\n(defn twice [x]\n  (* 3 x 1))\n")
      (let [{:keys [json]} (hook repo {:hook_event_name "Stop"} verify-on)]
        (is (= "block" (:decision json)))))
    (testing "`formwork verify --project` still means that one project"
      (is (= "" (:out (fw (str (fs/path repo "app")) ["verify" "--project" (str (fs/path repo "app"))] verify-on)))))))

(deftest monorepo-root-with-a-project-file
  (let [repo (project! "monodeps" {"deps.edn" "{:deps {app/app {:local/root \"app\"}}}\n"
                                   "app/deps.edn" "{:paths [\"src\"]}\n"
                                   "app/.clj-kondo/config.edn" "{:linters {:unused-binding {:level :error}}}\n"
                                   "app/src/app/core.clj" old-warnings})
        core (str (fs/path repo "app/src/app/core.clj"))]
    (fs/create-dirs (fs/path repo ".git"))
    (hook repo {:hook_event_name "SessionStart"})
    (testing "a module's warnings from before the session are not new"
      (spit core "\n(defn new-thing [y]\n  (* 2 y))\n" :append true)
      (is (= "" (:out (hook repo {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path "app/src/app/core.clj"}})))))
    (testing "after a command, the module's own configuration applies"
      (spit core "\n(defn third [z]\n  (let [w 2]\n    z))\n" :append true)
      (is (str/includes? (:out (hook repo {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "sed"}}))
                         "error: unused binding w")))))

(deftest a-clojure-file-edited-outside-projects
  (let [dir (project! "home" {"notes.txt" "x\n"})]
    (fs/create-dirs (fs/path dir ".git"))
    (spit (str (fs/path dir "script.clj")) "(defn add [a b]\n  (+ a b)\n")
    (is (str/includes? (:out (hook dir {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path "script.clj"}}))
                       "added `)`")
        "is checked")
    (testing "and that does not make its directory one formwork works in"
      (spit (str (fs/path dir "other.clj")) "(defn f [x]\n  (inc x)\n")
      (is (= "" (:out (hook dir {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "ls"}}))))
      (is (= "" (:out (hook dir {:hook_event_name "Stop"}))))
      (is (= "(defn f [x]\n  (inc x)\n" (slurp (str (fs/path dir "other.clj")))) "not touched"))))

(deftest what-is-not-a-monorepo-root
  (testing "a git repository without Clojure projects"
    (let [dir (project! "jsrepo" {"package.json" "{}\n" "src/a/b/c.js" "x\n"})]
      (fs/create-dirs (fs/path dir ".git"))
      (is (= [] (:modules (json/parse-string (:out (fw dir ["config" "--json"])) true))))))
  (testing "more projects than a monorepo has: a folder of unrelated work"
    (let [dir (project! "many" (into {} (for [i (range 21)] [(str "p" i "/bb.edn") "{}\n"])))]
      (fs/create-dirs (fs/path dir ".git"))
      (is (= [] (:modules (json/parse-string (:out (fw dir ["config" "--json"])) true))))))
  (testing "projects that are repositories of their own (checkouts side by side)"
    (let [dir (project! "checkouts" {"a/bb.edn" "{}\n" "b/deps.edn" "{}\n"})]
      (fs/create-dirs (fs/path dir ".git"))
      (fs/create-dirs (fs/path dir "a/.git"))
      (fs/create-dirs (fs/path dir "b/.git"))
      (is (= [] (:modules (json/parse-string (:out (fw dir ["config" "--json"])) true))))))
  (testing "nothing is remembered for any of them"
    (doseq [d ["jsrepo" "many" "checkouts"]]
      (hook (fs/path (:root *dirs*) d) {:hook_event_name "SessionStart"}))
    (is (empty? (fs/glob (fs/path (:root *dirs*) "cache" "formwork") "{jsrepo,many,checkouts}-*")))))

;; ------------------------------------------------------------------ large files

(defn- big-namespace
  "Namespace `ns`: `answer` first, then small functions up to `bytes`."
  [ns bytes]
  (let [sb (StringBuilder. (str "(ns " ns ")\n\n(defn answer [] 42)\n"))]
    (loop [i 0]
      (when (< (.length sb) bytes)
        (.append sb (str "\n(defn f" i " [x]\n  (+ x " i "))\n"))
        (recur (inc i))))
    (str sb)))

(deftest large-files
  (let [dir (project! "large" (assoc bb-project
                                     "bb.edn" "{:paths [\"src\"]\n :tasks {test {:extra-paths [\"test\"]\n               :task (do (require 'demo.core-test 'demo.big-test) (clojure.test/run-tests 'demo.core-test 'demo.big-test))}}}\n"
                                     "src/demo/big.clj" (big-namespace "demo.big" 420000)
                                     "test/demo/big_test.clj" "(ns demo.big-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.big :as big]))\n\n(deftest answer-test\n  (is (= 42 (big/answer))))\n"))
        big (str (fs/path dir "src/demo/big.clj"))
        edit! (fn [from to]
                (let [text (slurp big)]
                  (when-not (str/includes? text from) (throw (ex-info (str "not in big.clj: " from) {})))
                  (spit big (str/replace-first text from to))))
        bash #(hook dir {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "python3 edit.py"}} %)]
    (testing "a file over 0.2.0–0.7.0's limit of 400 KB is followed"
      (is (not (str/includes? (:out (hook dir {:hook_event_name "SessionStart"})) "too large")))
      (edit! "(defn answer [] 42)" "(defn answer [] (inc 41)")
      (is (str/includes? (:out (bash nil)) "src/demo/big.clj: Unbalanced delimiters were fixed")
          "a shell command's change is checked")
      (edit! "(defn answer [] (inc 41))" "(defn answer [] (inc 42))")
      (is (= "" (:out (bash nil))))
      (is (str/includes? (str (get-in (hook dir {:hook_event_name "PostToolBatch"} {:extra {"FORMWORK_VERIFY" "batch"}})
                                      [:json :hookSpecificOutput :additionalContext]))
                         "answer-test")
          "a change to it alone runs the tests")
      (edit! "(defn answer [] (inc 42))" "(defn answer []\n        42)")
      (is (str/includes? (:out (fw dir ["format"])) "src/demo/big.clj: formatted 1 form")
          "formatting what changed in the session includes it"))
    (testing "a file of 4 MB or more is not followed, and the user is told, once"
      (spit (str (fs/path dir "src/demo/data.clj"))
            (str "(ns demo.data)\n\n(def rows\n  [" (str/join " " (range 700000)) "])\n"))
      (let [start (:out (hook dir {:hook_event_name "SessionStart"}))]
        (is (str/includes? start "1 Clojure file is too large to follow (4 MB or more): src/demo/data.clj (4.8 MB)"))
        (is (str/includes? start "a shell command's change is not noticed"))
        (is (str/includes? start "Split it into smaller files, or raise the limit and accept slower checks")
            "what the user can do about it")
        (is (str/includes? start "{:files {:max-mb 5}} in .formwork.edn or ")))
      (is (not (str/includes? (:out (hook dir {:hook_event_name "SessionStart"})) "too large")))
      (let [doctor (:out (fw dir ["doctor"]))]
        (is (str/includes? doctor "Followed files: smaller than 4 MB (default)"))
        (is (str/includes? doctor (str "Not followed, too large to follow (4 MB or more): src/demo/data.clj (4.8 MB); "
                                       "only an edit tool's change to it is checked. Split it into smaller files, or raise the limit")))))
    (testing "the limit is a setting"
      (let [doctor (:out (fw dir ["doctor"] {:extra {"FORMWORK_FILES_MAX_MB" "5"}}))]
        (is (str/includes? doctor "Followed files: smaller than 5 MB (invocation)"))
        (is (not (str/includes? doctor "Not followed"))))
      (is (str/includes? (:out (fw dir ["doctor"] {:extra {"FORMWORK_FILES_MAX_MB" "40"}}))
                         "Followed files: smaller than 40 MB (invocation); a change to a file above 30 MB may take longer to check than the 300 s a hook may run"))
      (spit (str (fs/path dir ".formwork.edn")) "{:files {:max-mb 0.3}}\n")
      (let [doctor (:out (fw dir ["doctor"]))]
        (is (str/includes? doctor "Followed files: smaller than 300 KB (formwork (.formwork.edn))"))
        (is (str/includes? doctor "Not followed, too large to follow (300 KB or more): src/demo/data.clj (4.8 MB), src/demo/big.clj (420 KB); only an edit tool's change to one is checked. Split them")))
      (is (str/includes? (:out (hook dir {:hook_event_name "SessionStart"})) "2 Clojure files are too large to follow (300 KB or more)")
          "a new set of files is told again")
      (edit! "(defn answer []\n  42)" "(defn answer [] (inc 41)")
      (is (= "" (:out (bash nil))) "a shell command's change to a file over the limit is not noticed"))))

;; ------------------------------------------------------------------ configuration

(deftest configuration-precedence
  (let [dir (project! "prec" {"bb.edn" "{:paths [\"src\"]}\n"
                              ".cljfmt.edn" "{}\n"
                              ".formwork.edn" "{:verify {:auto :batch}}\n"})]
    (fs/create-dirs (fs/path (:root *dirs*) "config" "formwork"))
    (spit (str (fs/path (:root *dirs*) "config" "formwork" "config.edn"))
          "{:verify {:auto :each} :format {:formatter :zprint :auto :finish}}\n")
    (let [s (settings dir)]
      (is (= {:value "each" :source "user"} (select-keys (:verify/auto s) [:value :source]))
          "automatic runs requested by an untrusted .formwork.edn: the next layer decides")
      (is (= {:value "cljfmt" :source "project"} (:format/formatter s)) "the project's tooling beats the user")
      (is (= {:value "finish" :source "user"} (dissoc (:format/auto s) :file)) "the user beats the default")
      (is (= {:value [] :source "default"} (:tools s))))
    (fw dir ["trust"])
    (is (= {:value "batch" :source "formwork" :trusted-by "`formwork trust`"} (dissoc (:verify/auto (settings dir)) :file))
        "a trusted .formwork.edn beats the user")
    (is (= {:value "off" :source "invocation"} (:verify/auto (settings dir {:extra {"FORMWORK_VERIFY" "off"}})))
        "the invocation beats everything")
    (testing "lists may be written as sets, vectors or strings"
      (doseq [form ["#{:eval :test}" "[:eval :test]" "\"eval,test\""]]
        (spit (str (fs/path dir ".formwork.edn")) (str "{:tools " form "}\n"))
        (is (= #{"eval" "test"} (set (:value (:tools (settings dir))))) form)))))

;; Trust that survives a rebuilt container or a new worktree: the user's own folders, at any
;; content, never a repository's own say.
(deftest trusted-folders
  (let [root (str (:root *dirs*))
        dir (project! "work/app" (assoc bb-project ".formwork.edn" "{:verify {:auto :batch} :format {:executable [\"tools/zprint\"]}}\n"))
        user-config (fs/path root "config" "formwork" "config.edn")
        user! (fn [m] (fs/create-dirs (fs/parent user-config)) (spit (str user-config) (pr-str m)))
        verify (fn [& [trust]] (:verify/auto (settings dir (when trust {:extra {"FORMWORK_TRUST" trust}}))))]
    (testing "untrusted: the next layer decides"
      (is (= "off" (:value (verify)))))
    (testing "FORMWORK_TRUST: a folder above the project, at any content"
      (let [s (verify (str root "/work"))]
        (is (= ["batch" "formwork"] [(:value s) (:source s)]))
        (is (= (str "FORMWORK_TRUST, folder " root "/work") (:trusted-by s))))
      (is (= ["tools/zprint"] (:value (:format/executable (settings dir {:extra {"FORMWORK_TRUST" (str root "/work")}}))))
          "a formatter program too")
      (spit (str (fs/path dir ".formwork.edn")) "{:verify {:auto :each}}\n")
      (is (= "each" (:value (verify (str root "/work")))) "a changed file stays trusted")
      (is (= "each" (:value (verify (str "/nowhere:" root "/work")))) "folders separated by :")
      (is (= "each" (:value (verify "all")))))
    (testing "a folder covers only what is inside it"
      (is (= "off" (:value (verify (str root "/wor")))) "by path component, not by prefix")
      (is (= "off" (:value (verify (str root "/elsewhere")))))
      (is (= "off" (:value (verify "work"))) "a relative folder is ignored")
      (is (str/includes? (:out (fw dir ["doctor"] {:extra {"FORMWORK_TRUST" (str root "/elsewhere:work")}}))
                         (str "Trusted folders: " root "/elsewhere (FORMWORK_TRUST); ignored, not absolute paths: \"work\""))))
    (testing "through a link to the folder"
      (fs/create-sym-link (fs/path root "link") (fs/path root "work"))
      (is (= "each" (:value (verify (str root "/link"))))))
    (testing "the user configuration"
      (user! {:trust {:projects [(str root "/work")]}})
      (let [s (verify)]
        (is (= "each" (:value s)))
        (is (= (str ":trust in " user-config ", folder " root "/work") (:trusted-by s))))
      (let [doctor (:out (fw dir ["doctor"]))]
        (is (str/includes? doctor (str "Automatic verification: each (formwork (.formwork.edn; trusted by :trust in " user-config)))
        (is (str/includes? doctor (str "Trusted folders: " root "/work (" user-config ")")))
        (is (str/includes? doctor "Trust: .formwork.edn is trusted by :trust in")))
      (is (= "off" (:value (verify "none"))) "FORMWORK_TRUST replaces it")
      (user! {:trust {:projects :all}})
      (is (= (str ":trust in " user-config ", all projects") (:trusted-by (verify))))
      (testing "the hooks follow it"
        (spit (str (fs/path dir ".formwork.edn")) "{:verify {:auto :batch}}\n")
        (hook dir {:hook_event_name "SessionStart"})
        (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (- a b))\n")
        (is (str/includes? (get-in (hook dir {:hook_event_name "PostToolBatch"}) [:json :hookSpecificOutput :additionalContext])
                           "Tests were run automatically")))
      (testing "`formwork trust` says so"
        (is (str/includes? (:out (fw dir ["trust"])) "It was already trusted, at any content, by :trust in"))
        (is (str/includes? (:out (fw dir ["trust" "--remove"])) "It is still trusted, at any content, by :trust in"))))
    (testing "a repository cannot trust itself"
      (fs/delete user-config)
      (spit (str (fs/path dir ".formwork.edn")) "{:verify {:auto :batch} :trust {:projects :all}}\n")
      (is (= "off" (:value (verify))))
      (is (str/includes? (:out (fw dir ["doctor"])) ".formwork.edn sets :trust, which is ignored there")))))

(deftest discovery-cache-invalidation
  (let [dir (project! "cache" {"bb.edn" "{:paths [\"src\"]}\n"})]
    (is (str/includes? (:out (fw dir ["doctor"])) "Formatter: cljfmt"))
    (spit (str (fs/path dir ".zprintrc")) "{}\n")
    (is (str/includes? (:out (fw dir ["doctor"])) "Formatter: zprint") "a new configuration file is seen at once")
    (is (not (str/includes? (:out (fw dir ["doctor"])) "bb_test_guard.clj test")))
    (spit (str (fs/path dir "bb.edn")) "{:paths [\"src\"] :tasks {test (shell \"true\")}}\n")
    (is (str/includes? (:out (fw dir ["doctor"])) "bb_test_guard.clj test") "a changed bb.edn is read again")))

;; ------------------------------------------------------------------ installation

(deftest outside-clojure-projects
  (let [dir (project! "website" {"index.html" "<html></html>\n" "package.json" "{\"scripts\": {\"test\": \"true\"}}\n"})]
    (doseq [event [{:hook_event_name "SessionStart"}
                   {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "ls"}}
                   {:hook_event_name "Stop"}]]
      (is (= {:exit 0 :out ""} (select-keys (hook dir event) [:exit :out]))))
    (is (str/includes? (:out (fw dir ["doctor"])) "Status: inactive"))
    (testing "what an adapter asks first"
      (is (false? (:clojure-project (json/parse-string (:out (fw dir ["config" "--json"])) true)))))
    (is (not (fs/exists? (fs/path (:root *dirs*) "cache" "formwork"))) "no state is written for it")))

(deftest installed-elsewhere
  (let [bin (fs/path (:root *dirs*) "user-bin")
        dir (project! "other" bb-project)]
    (fs/create-dirs bin)
    (fs/create-sym-link (fs/path bin "formwork") launcher)
    (let [r @(p/process {:dir dir :out :string :err :out :env (env)} (str (fs/path bin "formwork")) "test")]
      (is (= 0 (:exit r)) (:out r))
      (is (str/includes? (:out r) "all passed") "a symlinked launcher finds its sources"))))

(deftest nothing-is-downloaded-without-setup
  (let [dir (project! "fresh" bb-project)
        opts {:kondo? false}]
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")
    (testing "without clj-kondo: repair still works, diagnostics are off, nothing is fetched"
      (is (str/includes? (:out (fw dir ["after-edit" "src/demo/core.clj"] opts)) "added `)`"))
      (is (not (fs/exists? (fs/path (:root *dirs*) "pods")))))
    (testing "doctor says what setup would add"
      (let [{:keys [out]} (fw dir ["doctor"] opts)]
        (is (str/includes? out "not installed: run `formwork setup`"))
        (is (str/includes? out "run `formwork setup` to add clj-kondo"))))))

(defn- stand-ins!
  "Executables that append the arguments they were called with to `log` and print a passing
   clojure.test summary: the command formwork builds becomes visible without the build tool."
  [names log]
  (let [d (fs/path (:root *dirs*) "stand-ins")]
    (fs/create-dirs d)
    (doseq [n names]
      (let [f (fs/path d n)]
        (spit (str f) (str "#!/bin/sh\necho \"" n " $*\" >> '" log "'\n"
                           "echo 'Ran 1 tests containing 1 assertions.'\necho '0 failures, 0 errors.'\n"))
        (fs/set-posix-file-permissions f "rwxr-xr-x")))
    (str d)))

(deftest leiningen-and-kaocha-commands
  (let [log (str (fs/path (:root *dirs*) "calls.log"))
        opts {:path-prefix (stand-ins! ["lein" "clojure" "java"] log)}
        called (fn [dir args]
                 (fs/delete-if-exists log)
                 (let [r (fw dir args opts)]
                   (assert (str/includes? (:out r) "all passed") (:out r))
                   (str/trim (slurp log))))]
    (testing "Leiningen: the whole suite, one namespace, one test"
      (let [dir (project! "leinproj" {"project.clj" "(defproject demo \"0.1.0\" :dependencies [[org.clojure/clojure \"1.12.0\"]])\n"
                                      "src/demo/core.clj" "(ns demo.core)\n"})]
        (is (str/includes? (:out (fw dir ["doctor"] opts)) "Runtime: JVM Clojure (Leiningen)"))
        (is (= "lein test" (called dir ["test"])))
        (is (= "lein test demo.core-test" (called dir ["test" "demo.core-test"])))
        (is (= "lein test :only demo.core-test/one" (called dir ["test" "demo.core-test/one"])))))
    (testing "kaocha: --focus, with formwork's guard loaded through the alias"
      (let [dir (project! "kaocha" {"deps.edn" "{:paths [\"src\"] :aliases {:test {:extra-deps {lambdaisland/kaocha {:mvn/version \"1.91.1392\"}} :main-opts [\"-m\" \"kaocha.runner\"]}}}\n"
                                    "src/demo/core.clj" "(ns demo.core)\n"})
            c (called dir ["test" "demo.core-test/one"])]
        (is (str/starts-with? c "clojure -Sdeps"))
        (is (str/includes? c "test_guard.clj"))
        (is (str/ends-with? c "-M:test:formwork/test --focus demo.core-test/one"))))
    (testing "cognitect test-runner: -n and -v"
      (let [dir (project! "cognitect" {"deps.edn" "{:paths [\"src\"] :aliases {:test {:main-opts [\"-m\" \"cognitect.test-runner\"]}}}\n"
                                       "src/demo/core.clj" "(ns demo.core)\n"})]
        (is (str/ends-with? (called dir ["test" "demo.core-test"]) "-M:test:formwork/test -n demo.core-test"))
        (is (str/ends-with? (called dir ["test" "demo.core-test/one"]) "-M:test:formwork/test -v demo.core-test/one"))
        (is (str/ends-with? (called dir ["test"]) "-M:test:formwork/test") "the whole suite, guarded")))
    (testing "an unknown runner: single tests are refused, not guessed"
      (let [dir (project! "custom" {"deps.edn" "{:paths [\"src\"] :aliases {:test {:main-opts [\"-m\" \"my.runner\"]}}}\n"
                                    "src/demo/core.clj" "(ns demo.core)\n"})]
        (is (str/includes? (:out (fw dir ["test" "demo.core-test"] opts)) "cannot select single tests"))))))

(deftest doctor-names-the-installation-and-another-formwork-on-the-path
  (let [dir (project! "app" {"bb.edn" "{:paths [\"src\"]}\n" "src/app/core.clj" "(ns app.core)\n"})
        plain (project! "plain" {"notes.txt" "hello\n"})
        other (fs/create-dirs (fs/path (:root *dirs*) "old-install" "bin"))
        exe (fs/path other "formwork")
        ran (fs/path (:root *dirs*) "old-formwork-ran")]
    (spit (str exe) (str "#!/bin/sh\ntouch '" ran "'\n"))
    (fs/set-posix-file-permissions exe "rwxr-xr-x")
    (testing "without another formwork, doctor says which installation runs"
      (let [out (:out (fw dir ["doctor"]))]
        (is (str/includes? out (str "Installation: formwork " (str/trim (slurp "resources/formwork/VERSION")))))
        (is (re-find #"`formwork` on the PATH: (none|this installation)" out))))
    (testing "an earlier formwork on the PATH is named, in projects and outside them, and not run"
      (doseq [d [dir plain]]
        (let [out (:out (fw d ["doctor"] {:path-prefix (str other)}))]
          (is (str/includes? out (str exe " is ANOTHER installation")) out)))
      (is (not (fs/exists? ran))))
    (testing "the launcher itself, reached through a link on the PATH, is this installation"
      (let [links (fs/create-dirs (fs/path (:root *dirs*) "links"))]
        (fs/create-sym-link (fs/path links "formwork") (fs/absolutize launcher))
        (is (str/includes? (:out (fw dir ["doctor"] {:path-prefix (str links)}))
                           "`formwork` on the PATH: this installation"))))))
