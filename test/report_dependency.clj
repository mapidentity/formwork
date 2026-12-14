;; formwork-report as a project uses it: a git dependency on formwork's repository, by release tag
;; and SHA, with :deps/root "report". Builds a throwaway git repository holding report/ (and,
;; like the real repository, other code at its root that must not reach the project), tags two
;; releases, and resolves them from consuming projects:
;;   - JVM (deps.edn, a :dev alias): only report/src enters the classpath; the namespace loads;
;;     without the alias it is absent; a tag pins the version; a new tag updates it; a local
;;     :override-deps replaces it; once cached, it resolves with the repository gone;
;;   - Babashka (bb.edn), with neither java nor JAVA_HOME available.
;; Uses a private GITLIBS directory; touches nothing of yours but the Maven cache (the
;; consuming project's own org.clojure/clojure). Run by `bb test:report`.
(ns report-dependency
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def report-dir (str (fs/canonicalize "report")))
;; the real path: on macOS the temporary directory is reached through a link (/var → /private/var),
;; and the tools print classpaths with the real one
(def work (str (fs/canonicalize (fs/create-temp-dir {:prefix "fw-report-dep-"}))))
(def repo (str (fs/path work "formwork.git-src")))
(def gitlibs (str (fs/path work "gitlibs")))
(def lib "io.github.mapidentity/formwork-report")
(def state-dir (str (fs/path work "state")))
(def failures (atom 0))

(defn check [what ok? & [detail]]
  (println (if ok? "  ok  " "  FAIL") what (if (and (not ok?) detail) (str "\n        " detail) ""))
  (when-not ok? (swap! failures inc)))

(defn sh [opts & args]
  (let [r (apply p/shell (merge {:out :string :err :string :continue true
                                 :extra-env {"GITLIBS" gitlibs "FORMWORK_STATE_DIR" state-dir}} opts)
                 args)]
    (assoc r :all (str (:out r) (:err r)))))

(defn git [& args] (apply sh {:dir repo} "git" "-c" "user.name=t" "-c" "user.email=t@localhost"
                          "-c" "commit.gpgsign=false" "-c" "tag.gpgsign=false" args))

(defn release! [tag]
  (git "add" "-A")
  (git "commit" "-q" "-m" tag)
  (git "tag" "-a" tag "-m" tag)
  (str/trim (:out (git "rev-parse" "--short=7" (str tag "^{commit}")))))

(defn coord [tag sha] {:git/url (str "file://" repo) :git/tag tag :git/sha sha :deps/root "report"})

(defn classpath-entries [s] (set (remove str/blank? (str/split (str/trim s) #":"))))

;; ------------------------------------------------------------------ the repository

(fs/create-dirs repo)
(git "init" "-q")
(fs/copy-tree (fs/path report-dir "src") (fs/path repo "report" "src"))
(fs/copy (fs/path report-dir "deps.edn") (fs/path repo "report" "deps.edn"))
(fs/create-dirs (fs/path repo "src" "formwork"))
(spit (str (fs/path repo "src" "formwork" "cli.clj")) "(ns formwork.cli) (throw (ex-info \"formwork's own code reached the project\" {}))\n")
(spit (str (fs/path repo "bb.edn")) "{:paths [\"src\"]}\n")
(def sha1 (release! "v9.0.1"))
(let [f (str (fs/path repo "report" "src" "formwork" "report.clj"))]
  (spit f (str/replace-first (slurp f) #"(?s)(\(def version\s+\"[^\"]*\"\s+)\"[^\"]+\"" "$1\"9.0.2\"")))
(def sha2 (release! "v9.0.2"))
(def released-version (second (re-find #"(?s)\(def version\s+\"[^\"]*\"\s+\"([^\"]+)\"" (slurp (str (fs/path report-dir "src" "formwork" "report.clj"))))))

;; ------------------------------------------------------------------ JVM

(def show-version "(require 'formwork.report) (println \"version\" formwork.report/version)")

(if-not (fs/which "clojure")
  (println "  skipped: JVM (no Clojure CLI on the PATH)")
  (let [proj (str (fs/path work "jvm"))
        deps (fn [tag sha] (spit (str (fs/path proj "deps.edn"))
                                 (pr-str {:paths ["src"]
                                          :aliases {:dev {:extra-deps {(symbol lib) (coord tag sha)}}
                                                    :report-local {:override-deps {(symbol lib) {:local/root report-dir}}}}})))]
    (println "JVM (Clojure CLI)")
    (fs/create-dirs (fs/path proj "src"))
    (deps "v9.0.1" sha1)
    (let [base (sh {:dir proj} "clojure" "-Spath")
          dev (sh {:dir proj} "clojure" "-Spath" "-A:dev")
          added (remove (classpath-entries (:out base)) (classpath-entries (:out dev)))]
      (check "resolves by tag and short SHA" (zero? (:exit dev)) (:all dev))
      (check "adds exactly one classpath entry, the library's report/src"
             (and (= 1 (count added)) (str/starts-with? (first added) gitlibs) (str/ends-with? (first added) "/report/src"))
             (pr-str added)))
    (let [r (sh {:dir proj} "clojure" "-M:dev" "-e" (str show-version " (require 'formwork.cli)"))]
      (check "loads formwork.report, and formwork's own code is not there"
             (and (str/includes? (:out r) (str "version " released-version))
                  (str/includes? (:all r) "formwork/cli"))
             (:all r)))
    (let [r (sh {:dir proj} "clojure" "-M" "-e" "(require 'formwork.report)")]
      (check "without the :dev alias the application does not have it"
             (and (not (zero? (:exit r))) (str/includes? (:all r) "formwork/report")) (:all r)))
    (deps "v9.0.2" sha2)
    (let [r (sh {:dir proj} "clojure" "-M:dev" "-e" show-version)]
      (check "a new tag updates it" (str/includes? (:out r) "version 9.0.2") (:all r)))
    (let [r (sh {:dir proj} "clojure" "-Spath" "-A:dev:report-local")]
      (check "a local :override-deps replaces it with this checkout's report/"
             (contains? (classpath-entries (:out r)) (str report-dir "/src")) (:all r)))
    (let [r (sh {:dir proj} "clojure" "-M:dev" "-e" "(require '[formwork.report :as r]) (println (r/loaded! \"src/a.clj\" {:content \"(ns a)\"}) (:written (r/status)))")]
      (check "calls work from the dependency (loaded! returns the event id, one report written)"
             (re-find #"(?m)^r[0-9a-f]{16}-1 1$" (:out r)) (:all r)))))

;; ------------------------------------------------------------------ Babashka without Java

(let [proj (str (fs/path work "bb"))
      bin (str (fs/path work "bin"))]
  (println "Babashka, no java on the PATH")
  (fs/create-dirs proj)
  (fs/create-dirs bin)
  (doseq [t ["bb" "git"]]
    (fs/create-sym-link (fs/path bin t) (fs/canonicalize (fs/which t))))
  (spit (str (fs/path proj "bb.edn")) (pr-str {:deps {(symbol lib) (coord "v9.0.1" sha1)}}))
  (let [env {"PATH" bin "HOME" (System/getProperty "user.home") "GITLIBS" gitlibs
             "FORMWORK_STATE_DIR" state-dir}
        run (fn [code] (let [r (p/shell {:dir proj :out :string :err :string :continue true :env env}
                                        (str (fs/path bin "bb")) "-e" code)]
                         (assoc r :all (str (:out r) (:err r)))))
        r (run (str show-version " (println \"cp\" (System/getProperty \"java.class.path\"))"))
        cp (some->> (re-find #"cp (.*)" (:out r)) second classpath-entries)]
    (check "resolves and loads with no java" (str/includes? (:out r) (str "version " released-version)) (:all r))
    (check "only the library's report/src from the repository"
           (and (seq cp) (every? #(or (not (str/starts-with? % gitlibs)) (str/ends-with? % "/report/src")) cp)
                (not-any? #(str/starts-with? % repo) cp))
           (pr-str cp))
    ;; the repository disappears: the resolved project still starts (cached classpath), and a
    ;; project resolving the same coordinate afresh finds it in the git library cache
    (fs/move repo (str repo ".gone"))
    (check "starts again with the repository unreachable" (str/includes? (:out (run show-version)) "version"))
    (fs/delete-tree (fs/path proj ".cpcache"))
    (let [r (run show-version)]
      (check "resolves afresh from the git library cache, with the repository unreachable"
             (str/includes? (:out r) "version") (:all r)))
    (fs/move (str repo ".gone") repo)
    (spit (str (fs/path proj "bb.edn")) (pr-str {:deps {(symbol lib) {:local/root report-dir}}}))
    (let [r (run "(println \"cp\" (System/getProperty \"java.class.path\"))")]
      (check "a :local/root coordinate uses this checkout's report/"
             (contains? (some->> (re-find #"cp (.*)" (:out r)) second classpath-entries) (str report-dir "/src"))
             (:all r)))))

(fs/delete-tree work)
(println (if (zero? @failures) "all dependency checks pass" (str @failures " dependency check(s) failed")))
(System/exit (if (zero? @failures) 0 1))
