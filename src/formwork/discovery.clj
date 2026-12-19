(ns formwork.discovery
  "What a project already has: its roots, its tooling and its conventions.

   Reading only — nothing here runs a command, installs anything or writes into the project.
   Commands found here are those the project declares in structured configuration (bb.edn
   tasks, deps.edn aliases, project.clj, Makefile targets, package.json scripts); text in
   documentation is listed, never executed.

   The result is cached in formwork's state directory and invalidated when any of the files
   it was read from changes (see `fingerprint`)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def project-markers ["deps.edn" "bb.edn" "project.clj" "shadow-cljs.edn"])

(def cljfmt-files [".cljfmt.edn" ".cljfmt.clj" "cljfmt.edn" "cljfmt.clj"])
(def zprint-files [".zprintrc" ".zprint.edn"])
(def doc-files ["AGENTS.md" "CLAUDE.md" ".github/copilot-instructions.md" "CONTRIBUTING.md" "README.md"])

;; ------------------------------------------------------------------ roots

(defn- ancestors-of [dir]
  (take-while some? (iterate fs/parent (fs/canonicalize dir))))

(defn repo-root
  "The nearest directory at or above `dir` that holds .git, or nil."
  [dir]
  (some #(when (fs/exists? (fs/path % ".git")) (str %)) (ancestors-of dir)))

(defn- marker?
  "Is `name` in `dir` a project file? A project.clj only when it defines a project (a source
   file of namespace `x.project` has the same name)."
  [dir name]
  (let [f (fs/path dir name)]
    (and (fs/regular-file? f)
         (or (not= "project.clj" name)
             (boolean (re-find #"\(defproject\s" (let [t (slurp (str f))] (subs t 0 (min 4000 (count t))))))))))

(defn module-root
  "The project (module) a path belongs to: the nearest directory at or above it that holds a
   project file. In a monorepo that is the module, not the repository root. nil when there
   is none."
  [path]
  (let [p (fs/canonicalize (or path "."))
        start (if (fs/directory? p) p (fs/parent p))]
    (some #(when (some (fn [m] (marker? % m)) project-markers) (str %))
          (ancestors-of start))))

(def max-modules
  "More projects than this below a directory that is not one itself, and formwork does not take
   it as a monorepo: more likely a folder of unrelated work."
  20)

(def ^:private module-depth
  "How deep below a monorepo root its projects are looked for (`services/billing/api` is 3)."
  4)

(def ^:private not-searched
  #{".git" ".hg" ".svn" "node_modules" "target" "out" "dist" "build" ".cpcache" ".clj-kondo" ".lsp"
    ".shadow-cljs" ".formwork" ".calva" ".idea" ".vscode" "resources"})

(defn modules-below
  "The projects below `dir` when `dir` is a monorepo root without a project file of its own:
   `dir` is inside a git repository and not inside a project, and there are 1 to `max-modules`
   directories with a project file at most `module-depth` levels below it (nested repositories
   are not looked into; nor are the directories of projects found, which are a project's own
   business). Canonical paths, sorted; nil otherwise."
  [dir]
  (let [d (fs/canonicalize (or dir "."))]
    (when (and (fs/directory? d) (nil? (module-root d)) (repo-root d))
      (let [found (volatile! (sorted-set))]
        (fs/walk-file-tree
         d {:max-depth module-depth
            :follow-links false
            :visit-file (fn [_ _] :continue)
            :visit-file-failed (fn [_ _] :continue)
            :pre-visit-dir (fn [p _]
                             (cond
                               (= p d) :continue
                               (> (count @found) max-modules) :terminate
                               (or (contains? not-searched (str (fs/file-name p)))
                                   (fs/exists? (fs/path p ".git"))) :skip-subtree
                               (some #(marker? p %) project-markers) (do (vswap! found conj (str p)) :skip-subtree)
                               :else :continue))})
        (when (<= 1 (count @found) max-modules) (vec @found))))))

(defn- upward
  "Directories from `root` up to the repository root (or `root` alone outside a repository)."
  [root]
  (let [stop (some-> (repo-root root) fs/canonicalize)
        dirs (ancestors-of root)]
    (if stop
      (concat (take-while #(not= % stop) dirs) [stop])
      [(first dirs)])))

;; ------------------------------------------------------------------ reading files

(defn- read-edn [f]
  (when (fs/regular-file? f)
    (try (edn/read-string {:default (fn [_ v] v)} (slurp (str f)))
         (catch Exception _ ::unreadable))))

(defn- read-project-clj
  "The `defproject` form of a project.clj as a map, read as data (never evaluated)."
  [f]
  (when (fs/regular-file? f)
    (try
      (let [form (edn/read-string {:default (fn [_ v] v) :readers {}}
                                  (-> (slurp (str f))
                                      ;; reader macros edn does not know, irrelevant for the keys used here
                                      (str/replace #"#\"" "\"")
                                      (str/replace #"#'" "")
                                      (str/replace #"#=" "")))]
        (when (and (seq? form) (= 'defproject (first form)))
          (into {:name (second form)} (map vec (partition 2 (drop 3 form))))))
      (catch Exception _ ::unreadable))))

(defn- makefile-targets [f]
  (when (fs/regular-file? f)
    (set (keep #(second (re-find #"^([A-Za-z0-9][A-Za-z0-9_.:-]*)\s*:(?!=)" %))
               (str/split-lines (slurp (str f)))))))

(defn- package-scripts [f]
  (when (fs/regular-file? f)
    (try (some-> (requiring-resolve 'cheshire.core/parse-string)
                 (apply [(slurp (str f))])
                 (get "scripts"))
         (catch Exception _ nil))))

;; ------------------------------------------------------------------ tasks

(def task-names
  {:test ["test"]
   :format ["fmt" "format" "fmt:fix" "format:fix" "cljfmt" "zprint"]
   :lint ["lint"]})

(defn- bb-task-text [task]
  (pr-str (if (map? task) (:task task) task)))

(defn- tasks
  "Commands the project declares, per purpose, in the order formwork prefers them: bb.edn
   tasks and Makefile targets (the project's entry points) before aliases and tool defaults."
  [{:keys [bb deps lein makefile scripts]}]
  (into {}
        (for [[purpose names] task-names]
          [purpose
           (vec
            (concat
             (for [n names :let [t (get-in bb [:tasks (symbol n)])] :when t]
               {:command ["bb" n] :source (str "bb.edn task `" n "`") :text (bb-task-text t)})
             (for [n names :when (contains? makefile n)]
               {:command ["make" n] :source (str "Makefile target `" n "`")})
             (when (= :test purpose)
               (concat
                (when-let [alias (get-in deps [:aliases :test])]
                  [{:command ["clojure" "-M:test"] :source "deps.edn alias :test"
                    :main-opts (:main-opts alias) :runtime :jvm}])
                (when lein
                  [{:command ["lein" "test"] :source "project.clj (lein test)" :runtime :lein}])))
             (for [n names :when (get scripts n)]
               {:command ["npm" "run" n] :source (str "package.json script `" n "`") :text (get scripts n)})))])))

;; ------------------------------------------------------------------ linter and formatter

(defn- kondo [root]
  (let [dir (some #(let [d (fs/path % ".clj-kondo")] (when (fs/directory? d) (str d))) (upward root))
        config (some-> dir (fs/path "config.edn") (#(when (fs/regular-file? %) (str %))))
        imports (when dir
                  (->> (fs/glob dir "*/*/config.edn") (map #(str (fs/parent %))) sort vec))]
    {:config-dir dir
     :config-file config
     :imports imports
     :cache-dir (some-> dir (fs/path ".cache") (#(when (fs/directory? %) (str %))))}))

(defn- first-file [root names]
  (some (fn [d] (some #(let [f (fs/path d %)] (when (fs/regular-file? f) (str f))) names))
        (upward root)))

(defn- mentions [text]
  (let [t (str text)]
    (cond (re-find #"zprint" t) :zprint
          (re-find #"cljfmt" t) :cljfmt)))

(defn- formatters
  "Which formatters the project shows signs of, with the evidence."
  [{:keys [root deps lein tasks]}]
  (let [cljfmt-config (first-file root cljfmt-files)
        zprint-config (first-file root zprint-files)
        alias-of (fn [fmt] (some (fn [[k v]] (when (= fmt (mentions (pr-str v))) k)) (:aliases deps)))
        plugin-of (fn [fmt] (when (and (map? lein) (= fmt (mentions (pr-str (:plugins lein))))) "project.clj :plugins"))]
    (into {}
          (for [fmt [:cljfmt :zprint]
                :let [config (case fmt :cljfmt cljfmt-config :zprint zprint-config)
                      lein-config (when (and (= :cljfmt fmt) (map? lein) (:cljfmt lein)) "project.clj :cljfmt")
                      command (some #(when (= fmt (mentions (str (:text %) " " (str/join " " (:command %))))) %)
                                    (:format tasks))
                      alias (alias-of fmt)
                      evidence (remove nil? [(when config (str (fs/relativize root config)))
                                             lein-config
                                             (some-> command :source)
                                             (when alias (str "deps.edn alias " alias))
                                             (plugin-of fmt)])]
                :when (seq evidence)]
            [fmt {:config config :command command :evidence (vec evidence)}]))))

(def formatter-libraries
  "The formatters' library names, as projects declare them (an unqualified name in project.clj
   is group and artifact both)."
  {:zprint #{'zprint/zprint}
   :cljfmt #{'dev.weavejester/cljfmt 'cljfmt/cljfmt}})

(defn- declared-libraries
  "The formatter library versions the project declares, per formatter, in this order: bb.edn
   :deps, deps.edn :deps, deps.edn aliases (by name), project.clj :dependencies, project.clj
   profiles (by name). Maven versions only. One entry per version, the first place it is
   declared: {:zprint [{:deps {zprint/zprint {:mvn/version \"1.3.0\"}} :version \"1.3.0\"
   :source \"deps.edn alias :fmt\"}]}."
  [{:keys [deps bb lein]}]
  (let [qualified #(if (namespace %) % (symbol (name %) (name %)))
        mvn (fn [m source]
              (when (map? m)
                (for [[lib coord] m
                      :when (and (symbol? lib) (map? coord) (string? (:mvn/version coord)))]
                  {:lib (qualified lib) :version (:mvn/version coord) :source source})))
        lein-deps (fn [v source]
                    (when (sequential? v)
                      (for [d v :when (and (vector? d) (symbol? (first d)) (string? (second d)))]
                        {:lib (qualified (first d)) :version (second d) :source source})))
        sorted (fn [m] (when (map? m) (sort-by (comp str key) m)))
        found (concat
               (when (map? bb) (mvn (:deps bb) "bb.edn :deps"))
               (when (map? deps) (mvn (:deps deps) "deps.edn :deps"))
               (when (map? deps)
                 (for [[alias a] (sorted (:aliases deps)) :when (map? a)
                       k [:extra-deps :deps :replace-deps]
                       d (mvn (get a k) (str "deps.edn alias " alias))]
                   d))
               (when (map? lein) (lein-deps (:dependencies lein) "project.clj :dependencies"))
               (when (map? lein)
                 (for [[profile m] (sorted (:profiles lein)) :when (map? m)
                       d (lein-deps (:dependencies m) (str "project.clj profile " profile))]
                   d)))]
    (into {}
          (for [[fmt libs] formatter-libraries
                :let [ds (filter #(libs (:lib %)) found)]
                :when (seq ds)]
            [fmt (second (reduce (fn [[seen out] {:keys [lib version source]}]
                                   (if (seen version)
                                     [seen out]
                                     [(conj seen version) (conj out {:deps {lib {:mvn/version version}} :version version :source source})]))
                                 [#{} []] ds))]))))

;; ------------------------------------------------------------------ inventory

(def inventory-version
  "Changes when the inventory gains or changes keys, so that cached inventories of an older
   formwork are made again (formwork.project/inventory)."
  2)

(defn fingerprint-files
  "Every file the inventory of `root` is read from (whether it exists or not)."
  [root]
  (let [dirs (upward root)]
    (distinct
     (concat (map #(str (fs/path root %)) (concat project-markers ["Makefile" "package.json" ".formwork.edn"]))
             (for [d dirs f (concat cljfmt-files zprint-files [".formwork.edn" ".clj-kondo/config.edn"])]
               (str (fs/path d f)))))))

(defn fingerprint [root]
  (vec (for [f (fingerprint-files root)]
         (when (fs/exists? f) [f (fs/file-time->millis (fs/last-modified-time f)) (fs/size f)]))))

(defn inventory
  "Everything formwork knows about the project at `root` (a module root)."
  [root]
  (let [root (str (fs/canonicalize root))
        base {:root root
              :repo-root (repo-root root)
              :name (str (fs/file-name root))
              :markers (vec (filter #(marker? root %) project-markers))
              :deps (read-edn (fs/path root "deps.edn"))
              :bb (read-edn (fs/path root "bb.edn"))
              :lein (read-project-clj (fs/path root "project.clj"))
              :shadow (read-edn (fs/path root "shadow-cljs.edn"))
              :makefile (makefile-targets (fs/path root "Makefile"))
              :scripts (package-scripts (fs/path root "package.json"))}
        with-tasks (assoc base :tasks (tasks base))]
    (assoc with-tasks
           :kondo (kondo root)
           :formatters (formatters with-tasks)
           :formatter-libraries (declared-libraries base)
           :formwork-config (some #(let [c (read-edn (fs/path % ".formwork.edn"))]
                                     (when c {:file (str (fs/path % ".formwork.edn")) :config c}))
                                  (upward root))
           :docs (vec (for [f doc-files :when (fs/regular-file? (fs/path root f))] f))
           :unreadable (vec (for [[k f] [[:deps "deps.edn"] [:bb "bb.edn"] [:lein "project.clj"] [:shadow "shadow-cljs.edn"]]
                                  :when (= ::unreadable (get base k))]
                              f)))))
