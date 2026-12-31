(ns formwork.project
  "One project (module) as formwork works on it: its root, what it has and how formwork is
   configured for it (`context`), the snapshot of its Clojure files that tells what a command
   changed, the analysis cache, what the agent knows about its tests, and its REPL daemon.

   Nothing is written into the project except the repairs and formatting formwork reports;
   what formwork remembers lives in its state directory (formwork.state)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [formwork.callers :as callers]
            [formwork.check :as check]
            [formwork.config :as config]
            [formwork.discovery :as discovery]
            [formwork.files :as files]
            [formwork.format :as fmt]
            [formwork.lint :as lint]
            [formwork.repair :as repair]
            [formwork.repl :as repl]
            [formwork.runtime :as runtime]
            [formwork.state :as state]))

(defn root
  "The project (module) root for `path`: the nearest ancestor holding a project file, else
   the directory itself. In a monorepo this is the module, not the repository."
  [path]
  (or (discovery/module-root (or path "."))
      (let [p (fs/canonicalize (or path "."))]
        (str (if (fs/directory? p) p (fs/parent p))))))

(defn boundary
  "Where formwork's own tools may act for work started in `dir`: the repository that holds it,
   else its project root."
  [dir]
  (or (discovery/repo-root (or dir ".")) (root dir)))

(declare module-of index-file)

(defn modules-below
  "formwork.discovery/modules-below: the projects below a monorepo root without a project file."
  [dir]
  (discovery/modules-below dir))

(defn monorepo-file
  "The state file that marks `dir` as a monorepo root formwork has taken on: written by a
   snapshot that found projects below it. A snapshot alone does not mark a directory: checking a
   Clojure file edited outside any project takes one of the file's directory."
  [dir]
  (state/file (str (fs/canonicalize (or dir "."))) "monorepo.edn"))

(defn session-root
  "Where formwork keeps what it remembers for work started in `dir`: the project around it, or
   `dir` itself when a session start took it on as a monorepo root. nil elsewhere."
  [dir]
  (or (discovery/module-root (or dir "."))
      (when (fs/exists? (monorepo-file dir))
        (str (fs/canonicalize (or dir "."))))))

(defn snapshot?
  "Has a snapshot been taken for `project-root`?"
  [project-root]
  (fs/exists? (index-file project-root)))

(defn resolve-path
  "Absolute path of `path` given relative to the project root (absolute paths stay)."
  [project-root path]
  (let [p (str path)]
    (str (fs/normalize (if (fs/absolute? p) (fs/path p) (fs/path project-root p))))))

(defn state-path
  "Where formwork keeps what it remembers about a project (not created here)."
  [project-root]
  (state/project-dir project-root))

(defn state-dir
  "The project's state directory, created when needed; nil when it cannot be."
  [project-root]
  (state/ensure-dir! project-root))

(defn inventory
  "What the project has (formwork.discovery), cached in the state dir and read again when one
   of the files it came from changes. Nothing is written for a directory that is not a
   Clojure project."
  [project-root]
  (let [f (state/file project-root "discovery.edn")
        fp (discovery/fingerprint project-root)
        cached (state/read-edn f)]
    (if (and cached (= fp (:fingerprint cached)) (= discovery/inventory-version (:version cached)))
      (:inventory cached)
      (let [inv (discovery/inventory project-root)]
        (when (and (seq (:markers inv)) (state/ensure-dir! project-root))
          (state/write-edn! f {:fingerprint fp :version discovery/inventory-version :inventory inv}))
        inv))))

(defn context
  "Everything a command needs to know about the project at `project-root`: its inventory, the
   effective configuration (formwork.config) and its runtime backend. `opts` are the
   invocation's options."
  [project-root & [opts]]
  (let [inv (inventory project-root)
        cfg (config/resolve-config inv opts)
        choice (config/value cfg :runtime)]
    {:root project-root
     :inventory inv
     :config cfg
     :runtime (runtime/select project-root (when-not (= :auto choice) (name choice)))}))

(defn kondo-project
  "Where clj-kondo finds the project's configuration and keeps its analysis cache: the
   project's own .clj-kondo directory (the nearest one up to the repository root) and its
   cache when the project already has one; otherwise a cache in formwork's state dir, so that
   nothing is written into the project."
  [project-root]
  (let [{:keys [config-dir cache-dir]} (:kondo (inventory project-root))]
    (cond-> {:root project-root
             :cache-dir (or cache-dir (str (fs/path (state-path project-root) "kondo")))}
      config-dir (assoc :config-dir config-dir))))

;; ------------------------------------------------------------------ snapshot
;;
;; files.edn     {rel {:stamp [modified-millis size] :sha text-sha}}  the files as formwork last
;;               saw them; a changed stamp means: read the file and compare its text
;; baseline.edn  {rel sha}  the files when the session started ("changed in this session")
;; analyzed.edn  {rel stamp}  the files whose analysis is in the clj-kondo cache
;; blobs/<sha>   the texts

(defn max-bytes
  "The size (bytes) from which the Clojure files under `project-root` are not followed: the
   `:files {:max-mb N}` setting where the scan starts (the project, or the monorepo root). Only
   an edit tool's change to a larger file is checked; a shell command's change to one is not
   noticed, and formatting at the end of a turn, automatic verification and the analysis of
   other files' calls into it leave it out. The default, 4 MB, is ten times 0.2.0–0.7.0's
   400 KB: checking a change to a large file costs up to about 8 s per MB (both texts linted,
   the nesting rule over the whole file), so a shell command's change to a file just under it,
   with a repair, took 34 s on a development machine."
  [project-root]
  (long (* 1e6 (config/value (:config (context project-root)) :files/max-mb))))

(defn- scan-files
  "formwork.files/scan with the project's limit."
  [project-root]
  (files/scan project-root (max-bytes project-root)))

(defn oversized
  "The Clojure files under `project-root` too large to follow (formwork.files/oversized)."
  [project-root]
  (files/oversized project-root (max-bytes project-root)))

(defn clojure-files
  "Relative paths of the project's Clojure files (formwork.files/scan)."
  [project-root]
  (sort (keys (scan-files project-root))))

(defn- index-file [project-root] (state/file project-root "files.edn"))
(defn- baseline-file [project-root] (state/file project-root "baseline.edn"))

(defn- read-index [project-root] (state/read-edn (index-file project-root)))

(defn- text-of [project-root rel]
  (try (slurp (str (fs/path project-root rel))) (catch Exception _ nil)))

(defn snapshot-text
  "The text of `rel` when formwork last saw it, or nil."
  [project-root rel]
  (state/blob project-root (:sha (get (read-index project-root) rel))))

(defn- lintable? [rel] (contains? #{"clj" "cljs" "cljc" "bb"} (fs/extension rel)))

(defn- analysis-todo
  "The lintable files of `scan` whose analysis is not in the clj-kondo cache (all of them the
   first time)."
  [project-root scan]
  (let [done (when (fs/directory? (:cache-dir (kondo-project project-root)))
               (state/read-edn (state/file project-root "analyzed.edn")))]
    (sort (for [[rel st] scan :when (and (lintable? rel) (not= st (get done rel)))] rel))))

(defn- module-scans
  "`scan` (relative to `project-root`) split by module: [[module-root module-scan] ..], each
   module's files relative to its own root. Files outside every project (in a monorepo root
   without a project file) belong to none."
  [project-root scan]
  (let [root (str (fs/canonicalize project-root))
        of (module-of root)
        root-is-project? (some? (discovery/module-root root))]
    (for [[m rels] (group-by #(str (fs/canonicalize (of %))) (keys scan))
          :when (or (not= m root) root-is-project?)]
      [m (into {} (for [r rels]
                    [(if (= m root) r (str/join "/" (map str (fs/relativize m (fs/path root r))))) (get scan r)]))])))

(defn analyze!
  "Brings the clj-kondo analysis cache up to date for the files that changed since it was
   last brought up to date (all of them the first time). Returns how many were analysed."
  [project-root & [scan]]
  (let [scan (or scan (scan-files project-root))
        todo (analysis-todo project-root scan)]
    (when (seq todo)
      (lint/analyze! (kondo-project project-root) (map #(str (fs/path project-root %)) todo))
      (state/write-edn! (state/file project-root "analyzed.edn") (into {} (filter (comp lintable? key)) scan)))
    (count todo)))

(defn analyze-modules!
  "`analyze!` for every module under `project-root`, each into its own module's cache (the one
   its files are checked with). Returns how many files were analysed."
  [project-root & [scan]]
  (reduce + 0 (for [[m s] (module-scans project-root (or scan (scan-files project-root)))]
                (analyze! m s))))

(def background-above
  "More files than this to analyse — the first session in a large project — and the analysis
   runs in a background process, so that the session starts at once. Until it has finished,
   findings that need other namespaces (an unresolved var there, a wrong arity) can be missed."
  300)

(declare process-alive?)

(defn analysis-running? [project-root]
  (process-alive? (state/read-edn (state/file project-root "analyzing.edn"))))

(defn- self-command
  "The command that runs this formwork with `args` (nil when that is not known)."
  [args]
  (or (when-let [cfg (System/getProperty "babashka.config")]
        (when-let [bb (runtime/bb-executable)]
          (into [bb "--config" cfg "--deps-root" (str (fs/parent cfg)) "-m" "formwork.cli"] args)))
      (when-let [home (state/installation-dir)]
        (let [launcher (fs/path home "bin" "formwork")]
          (when (fs/executable? launcher)
            (into [(str launcher)] args))))))

(defn analyze-in-background!
  "Starts `formwork analyze` for the project as a process of its own (one at a time) and
   returns at once. Returns true when it is running."
  [project-root]
  (or (analysis-running? project-root)
      (when-let [cmd (self-command ["analyze" "--project" (str project-root)])]
        (try (apply p/process {:dir (str project-root) :in :discard :out :discard :err :discard}
                    (concat (when (fs/which "setsid") ["setsid"]) cmd))
             true
             (catch Exception _ false)))))

(declare test-stamps read-verify-state write-verify-state! modules)

(defn snapshot!
  "Records every Clojure file as the session finds it (the baseline for 'changed' and 'new')
   and brings the analysis cache up to date (with `classpath`, also for the dependencies,
   which takes longer). Returns the number of files."
  [project-root & [{:keys [classpath]}]]
  (let [scan (scan-files project-root)
        entries (into {} (for [[rel st] scan
                               :let [text (text-of project-root rel)]
                               :when text]
                           [rel {:stamp st :sha (state/put-blob! project-root text)}]))]
    (state/with-lock project-root
      (state/write-edn! (index-file project-root) entries)
      (state/write-edn! (baseline-file project-root) (update-vals entries :sha))
      (if-let [ms (when-not (discovery/module-root project-root) (modules-below project-root))]
        (state/write-edn! (monorepo-file project-root) {:modules ms})
        (try (fs/delete-if-exists (monorepo-file project-root)) (catch Exception _ nil)))
      (state/gc-blobs! project-root (set (map :sha (vals entries))))
      ;; a session starts here: nothing has changed yet, so there is nothing to verify
      (doseq [m (modules project-root)]
        (write-verify-state! m (merge (select-keys (read-verify-state m) [:names :keys :shown :disabled])
                                      {:tested (test-stamps m)}))))
    (when classpath (lint/analyze-classpath! (kondo-project project-root) classpath))
    (let [ms (module-scans project-root scan)]
      (when-not (and (> (reduce + 0 (for [[m s] ms] (count (analysis-todo m s)))) background-above)
                     (analyze-in-background! project-root))
        (doseq [[m s] ms] (analyze! m s))))
    (count entries)))

(defn changes!
  "Clojure files created or modified since formwork last saw them: [{:path rel :old text|nil
   :new text}]. Updates what formwork has seen. Without a snapshot, takes one and returns nil."
  [project-root]
  (if-not (read-index project-root)
    (do (snapshot! project-root) nil)
    (state/with-lock project-root
      (let [index (or (read-index project-root) {})
            scan (scan-files project-root)
            seen (for [[rel st] scan
                       :let [prev (get index rel)]
                       :when (not= st (:stamp prev))
                       :let [text (text-of project-root rel)]
                       :when text]
                   {:path rel :stamp st :new text :sha (files/sha1 text) :prev prev})
            changed (vec (for [{:keys [sha prev] :as c} seen
                               :when (not= sha (:sha prev))]
                           (assoc c :old (state/blob project-root (:sha prev)))))
            index' (into (select-keys index (keys scan))
                         (for [{:keys [path stamp new]} seen]
                           [path {:stamp stamp :sha (state/put-blob! project-root new)}]))]
        (when (not= index index') (state/write-edn! (index-file project-root) index'))
        (mapv #(select-keys % [:path :old :new]) changed)))))

(defn remember!
  "Updates what formwork has seen of one file after it checked (or rewrote) it."
  [project-root rel]
  (state/with-lock project-root
    (let [index (or (read-index project-root) {})
          f (fs/path project-root rel)
          st (files/stamp f)
          text (when st (text-of project-root rel))]
      (state/write-edn! (index-file project-root)
                        (if text
                          (assoc index rel {:stamp st :sha (state/put-blob! project-root text)})
                          (dissoc index rel))))))

(defn changes-since-baseline
  "Clojure files whose text differs from the session baseline (new files included), or nil
   without a baseline."
  [project-root]
  (when-let [base (state/read-edn (baseline-file project-root))]
    (let [index (or (read-index project-root) {})]
      (vec (for [[rel st] (sort (scan-files project-root))
                 :let [sha (if (= st (:stamp (get index rel)))
                             (:sha (get index rel))
                             (some-> (text-of project-root rel) files/sha1))]
                 :when (and sha (not= sha (get base rel)))]
             {:path rel})))))

(defn baseline
  "The text of `rel` when the session started (nil for a file the session created), or
   ::none when there is no session baseline."
  [project-root rel]
  (if-let [base (state/read-edn (baseline-file project-root))]
    (state/blob project-root (get base rel))
    ::none))

(defn write-source!
  "Rewrites project file `rel` from `expected` to `new-text` (formwork.files/write-source!)
   and remembers the result. Returns :written, :changed or {:error message}."
  [project-root rel expected new-text]
  (let [r (files/write-source! (fs/path project-root rel) expected new-text)]
    (when (= :written r) (remember! project-root rel))
    r))

(defn formatter-installation
  "Which installation of the formatter formats the module at `module-root`
   (formwork.format/installation): `cfg`'s formatter (or `formatter`) and program setting, the
   versions the module declares, the PATH."
  [module-root cfg & [formatter]]
  (let [formatter (or formatter (config/value cfg :format/formatter))
        {:keys [value source file]} (get cfg :format/executable)]
    (fmt/installation formatter
                      {:configured (when (sequential? value)
                                     {:command value
                                      :source (case source
                                                :formwork (str (fs/file-name file))
                                                :user "your formwork configuration"
                                                :invocation "FORMWORK_FORMAT_EXECUTABLE"
                                                (name source))})
                       :programs? (not (false? value))
                       :declared (get-in (inventory module-root) [:formatter-libraries formatter])
                       ;; a path in .formwork.edn is the file's own; any other, the module's
                       :root (if (and (= :formwork source) file) (str (fs/parent file)) module-root)})))

(defn nesting-opts
  "How nesting notes are judged in a project (options of formwork.check/change): `:layout`, the
   project formatter's layout of a text (formwork.format/layout-fn of the module's
   installation), loaded only when a note would be shown; `:nesting?` false in a zprint project
   whose zprint installation is not there, because zprint's own layouts (a binding value on the
   next line, an argument after a list head) contradict the indentation rule the notes rest on,
   and formwork could not tell them from mistakes."
  [project-root cfg]
  (let [inst (formatter-installation project-root cfg)
        engine (delay (fmt/layout-fn inst {:root project-root
                                            :formatter-config (get-in (inventory project-root) [:formatters (:formatter inst) :config])}))]
    {:nesting? (not (and (= :zprint (:formatter inst)) (not (fmt/installed? inst))))
     :layout (fn [text] (when-let [f @engine] (f text)))}))

(defn refresh-analysis!
  "Brings the analysis cache up to date for `changed` ([{:path :new}], what one command changed),
   before any of them is checked: otherwise a file would be checked against what the others
   held before the command, and a function renamed everywhere at once reported as unresolved.
   Files that do not read are left out. More than `background-above` files are analysed in the
   background."
  [project-root changed]
  (if (> (count changed) background-above)
    (analyze-in-background! project-root)
    (let [texts (into {} (map (juxt :path :new)) changed)
          readable (into {} (filter (fn [[rel text]] (and (lintable? rel) (nil? (repair/check text rel))))) texts)]
      (doseq [[m files] (module-scans project-root readable)]
        (lint/analyze! (kondo-project m) (map #(str (fs/path m %)) (keys files)))))))

(defn- broken-elsewhere
  "What the change of `mrel` in `module` broke in the module's other files
   (formwork.callers/broken), with paths relative to `root`, where the session's snapshot is."
  [root module mrel {:keys [text changed]} start project report]
  (let [of (module-of root)
        in-root (fn [p] (if (= module root) p (str/join "/" (map str (fs/relativize root (fs/path module p))))))]
    (->> (callers/broken {:path mrel
                          :before (:before changed)
                          :after text
                          :start (when (string? start) start)
                          :vars (:vars changed)
                          :files (sort (for [p (keys (files/scan module (max-bytes root)))
                                             :when (and (lintable? p) (not= p mrel)
                                                        (= module (str (fs/canonicalize (of (in-root p))))))]
                                         p))
                          ;; not `slurp`, which takes twice as long
                          :text-of #(try (String. (java.nio.file.Files/readAllBytes (fs/path module %)) "UTF-8")
                                         (catch java.io.IOException _ nil))
                          :start-of #(let [t (baseline root (in-root %))] (when (string? t) t))
                          :project project
                          :report report})
         (mapv #(update % :path in-root))
         not-empty)))

(defn check-file!
  "Checks Clojure file `rel` after a change: repairs it in place when that is safe, refreshes
   the analysis cache and returns the formwork.check/change result. `project-root` is where
   the session's snapshot is kept (the project, or a monorepo root); `rel` is relative to it and
   names the file in the notes. The file is checked as part of its own module: that module's
   configuration, clj-kondo configuration and cache. 'New' diagnostics and nesting notes are
   those that neither the text before the change nor the file as the session found it had.
   The text before: `:before` when the options have it (nil: a file the change created), else
   the snapshot text (what formwork last saw). What the change broke in other files of the module
   is in `:elsewhere` (formwork.callers/broken), with paths relative to `project-root`."
  [project-root rel & [{:keys [before repair? lint?] :or {repair? true lint? true} :as opts}]]
  (let [f (fs/path project-root rel)
        new-text (slurp (str f))
        ;; after a shell command the snapshot already holds the new text (formwork.project/
        ;; changes!), so a file the command created must not be looked up there
        old-text (if (contains? opts :before) before (snapshot-text project-root rel))
        start (baseline project-root rel)
        root (str (fs/canonicalize project-root))
        module (or (discovery/module-root (str f)) root)
        mrel (if (= module root) rel (str/join "/" (map str (fs/relativize module (fs/canonicalize f)))))
        project (kondo-project module)
        cfg (:config (context module))
        r (check/change (merge {:path mrel :display-path rel :old-text old-text :new-text new-text :project project
                                :baseline-text (when (string? start) start)
                                :repair? repair?
                                :lint? (and lint? (boolean (config/value cfg :lint/enabled)))
                                :callers? true
                                :report (config/value cfg :lint/report)}
                               (nesting-opts module cfg)))
        written (when (= :repaired (:status r)) (files/write-source! f new-text (:text r)))
        r (cond
            (or (nil? written) (= :written written)) r
            ;; not repaired after all: say so instead of describing a change that did not happen
            (= :changed written)
            (assoc r :status :unreadable
                     :note "The file changed again while formwork was checking it, so the delimiter repair was not applied; it is checked again after the next change.")
            :else
            (assoc r :status :unreadable
                     :note (str "WARNING: this file does not read as Clojure, and formwork could not write the repair ("
                                (:error written) "). Fix the delimiters: " (:summary r) ".")))]
    (when (and (not= :unreadable (:status r)) (lintable? rel))
      (try (lint/lint-paths [f] project) (catch Exception _ nil)))
    (remember! project-root rel)
    (let [elsewhere (when (and (:changed r) (not= :unreadable (:status r)))
                      (try (broken-elsewhere root module mrel r start project (config/value cfg :lint/report))
                           (catch Exception _ nil)))]
      (cond-> (dissoc r :changed)
        elsewhere (assoc :elsewhere elsewhere)
        ;; the same text as formwork last saw: the tool did not change this file
        (and old-text (= old-text new-text)) (assoc :unchanged? true)))))

;; ------------------------------------------------------------------ verification state

(defn- module-of
  "A function from a file path relative to `project-root` to its module root (memoized by
   directory)."
  [project-root]
  (let [by-dir (memoize (fn [dir] (or (discovery/module-root dir) project-root)))]
    (fn [rel] (by-dir (str (fs/parent (fs/path project-root rel)))))))

(defn modules
  "The module roots of the Clojure files under `project-root`: in a monorepo every module
   with files, otherwise just the project."
  [project-root]
  (let [of (module-of project-root)
        root (str (fs/canonicalize project-root))]
    (->> (clojure-files project-root)
         (map of)
         (map #(str (fs/canonicalize %)))
         (filter #(fs/starts-with? % root))
         (cons root)
         distinct
         vec)))

(def config-file-names ["deps.edn" "bb.edn" "project.clj" "shadow-cljs.edn"])

(defn test-stamps
  "Stamps of everything a test result of the module at `project-root` depends on: its Clojure
   files (not those of modules nested in it) and its project files."
  [project-root]
  (let [of (module-of project-root)
        root (str (fs/canonicalize project-root))
        scan (scan-files project-root)]
    (into {} (concat
              (for [rel config-file-names
                    :let [st (files/stamp (fs/path project-root rel))]
                    :when st]
                [rel st])
              (for [[rel st] scan
                    :when (= root (str (fs/canonicalize (of rel))))]
                [rel st])))))

(defn- verify-file [project-root] (state/file project-root "verify.edn"))

(defn read-verify-state
  "What the agent knows about the tests: {:tested stamps :names :keys :shown :disabled}
   (see formwork.verify), or nil before the first snapshot or test run."
  [project-root]
  (state/read-edn (verify-file project-root)))

(defn write-verify-state! [project-root data]
  (state/write-edn! (verify-file project-root) data))

(defn update-verify-state!
  "Applies `f` to the verification state under the project's lock."
  [project-root f]
  (state/with-lock project-root
    (write-verify-state! project-root (f (read-verify-state project-root)))))

;; ------------------------------------------------------------------ runtime / tests

(defn runtime
  "The runtime backend for the project (see formwork.runtime), as configured."
  [project-root & [opts]]
  (:runtime (context project-root opts)))

(defn classpath
  "The project's classpath, {:classpath s} or {:error message}."
  [project-root & [rt]]
  (runtime/classpath project-root (or rt (runtime project-root))))

(def project-side-resources
  "Code that runs inside the project's own process, not in formwork's."
  ["formwork/hang.clj" "formwork/test_guard.clj" "formwork/repl_server.clj"      ; JVM
   "formwork/bb_test_guard.clj" "formwork/bb_test_runner.clj" "formwork/bb_repl_server.clj"]) ; Babashka

(defn- materialize-resources!
  "Copies the project-side files into the state dir (the project's process needs them as
   files, next to each other; a temporary directory when the state dir cannot be written) and
   returns {resource path}."
  [project-root]
  (let [dir (or (state/ensure-dir! project-root)
                (str (fs/create-temp-dir {:prefix "formwork-"})))]
    (into {}
          (for [r project-side-resources]
            (let [target (str (fs/path dir (fs/file-name r)))
                  content (slurp (io/resource r))]
              (when-not (and (fs/exists? target) (= content (slurp target)))
                (state/write! target content))
              [r target])))))

(defn test-command
  "How to run the project's tests (`target`: all | a namespace | ns/var): {:command [...]
   :source s} or {:error message}, :no-tests true when the project has no tests to run."
  [{:keys [root runtime config]} target]
  (runtime/test-command root runtime target (materialize-resources! root) (:test/command config)))

;; ------------------------------------------------------------------ REPL daemon

(defn started-at
  "The start time of process `pid` as a string, or nil."
  [pid]
  (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .info .startInstant (.orElse nil) str))

(defn- daemon-info [project-root]
  (state/read-edn (state/file project-root "repl.edn")))

(defn process-alive?
  "Is the process described by `info` ({:pid :started}, written by formwork) still running?
   Checked by its process id *and* its start time, so that a process that got the id of one
   that exited is never taken for it (or stopped)."
  [{:keys [pid started]}]
  (boolean (and pid
                (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) (.isAlive))
                (or (nil? started) (= started (started-at pid))))))

(defn- deps-stamp
  "When the project configuration last changed (a running REPL then has a stale classpath)."
  [project-root]
  (some->> ["deps.edn" "bb.edn"]
           (map #(fs/path project-root %))
           (filter fs/exists?)
           seq
           (map #(fs/file-time->millis (fs/last-modified-time %)))
           (apply max)))

(defn stop-daemon! [project-root]
  (when-let [{:keys [pid started] :as info} (daemon-info project-root)]
    (when (and started (process-alive? info))
      (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) (.destroyForcibly)))
    (fs/delete-if-exists (state/file project-root "repl.edn"))
    true))

(defn- start-daemon! [project-root rt]
  (if-let [dir (state-dir project-root)]
    (let [files (materialize-resources! project-root)
          cmd (runtime/repl-command project-root rt files
                                    [repl/marker "--socket" dir (or (System/getenv "FORMWORK_REPL_IDLE_MINUTES") "30")])]
      (if (:error cmd)
        cmd
        (let [token (str (java.util.UUID/randomUUID))
              token-file (fs/path dir "token")]
          (fs/delete-if-exists (fs/path dir "repl.edn"))
          (spit (str token-file) token)
          (try (fs/set-posix-file-permissions token-file "rw-------") (catch Exception _ nil))
          ;; a session of its own, so that the daemon outlives the hook or command that started it
          (apply p/process {:dir project-root
                            :out :write :out-file (io/file dir "repl.log")
                            :err :out
                            :in :pipe}
                 (concat (when (fs/which "setsid") ["setsid"]) (:command cmd)))
          (loop [n 0]
            (let [info (daemon-info project-root)]
              (cond
                (and info (process-alive? info))
                (let [info (assoc info :deps-stamp (deps-stamp project-root) :started (started-at (:pid info)))]
                  (state/write-edn! (state/file project-root "repl.edn") info)
                  (assoc info :token token :started? true))
                (> n 900) {:error (str "The project REPL did not start within 90 s. Log:\n"
                                       (let [log (fs/path dir "repl.log")]
                                         (when (fs/exists? log)
                                           (str/join "\n" (take-last 25 (str/split-lines (slurp (str log))))))))}
                :else (do (Thread/sleep 100) (recur (inc n)))))))))
    {:error (str "formwork cannot write its state directory " (state-path project-root)
                 ", which the REPL needs (set FORMWORK_STATE_DIR to a writable directory).")}))

(defn ensure-daemon!
  "Returns {:port :pid :token} of the project's REPL daemon, starting it when needed (also
   after deps.edn or bb.edn changed), or {:error message}."
  [project-root & [rt]]
  (let [info (daemon-info project-root)
        alive? (and info (process-alive? info))]
    (cond
      (and alive? (= (:deps-stamp info) (deps-stamp project-root)))
      (assoc info :token (str/trim (slurp (state/file project-root "token"))))
      :else
      (do (when info (stop-daemon! project-root))
          (cond-> (start-daemon! project-root (or rt (runtime project-root)))
            alive? (assoc :note ";; the project configuration changed: the REPL was restarted with the new classpath")
            (and info (not alive?)) (assoc :note ";; the REPL process had exited and was restarted; earlier REPL definitions are gone"))))))

(defn request!
  "Sends one request to the daemon. Returns {:response m} | {:timeout true} | {:dead true}.
   On timeout the daemon is stopped: a tight loop cannot be interrupted reliably."
  [project-root {:keys [port token]} req timeout-ms]
  (try
    (with-open [sock (java.net.Socket.)]
      (.connect sock (java.net.InetSocketAddress. (java.net.InetAddress/getLoopbackAddress) (int port)) 5000)
      (.setSoTimeout sock (int timeout-ms))
      (let [out (java.io.PrintWriter. (java.io.OutputStreamWriter. (.getOutputStream sock) "UTF-8") true)
            in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock) "UTF-8"))]
        (.println out (binding [*print-length* nil *print-level* nil] (pr-str (assoc req :token token))))
        (if-let [line (.readLine in)]
          {:response (edn/read-string {:default (fn [_ v] v)} line)}
          {:dead true})))
    (catch java.net.SocketTimeoutException _
      (stop-daemon! project-root)
      {:timeout true})
    (catch java.io.IOException _
      (stop-daemon! project-root)
      {:dead true})))
