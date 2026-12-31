(ns formwork.lint
  "Static diagnostics through clj-kondo, as the project configured it.

   formwork changes nothing about what clj-kondo finds: the project's .clj-kondo
   configuration (with its hooks, imported library configurations, exclusions and levels)
   decides, and without one clj-kondo's own defaults apply. formwork decides only what to
   *push* to the agent after an edit — the findings the edit introduced that the
   :lint/report setting selects. A finding is selected by its kind (`tier`) or by its level:

     :broken      the code will not read, compile or run (unresolved symbol or var, wrong
                  arity, …), or the project's configuration makes it an error
     :suspicious  very likely a bug (discarded value, unused binding, inline def, …)
     :style       everything else
     :error :warning :info   clj-kondo's level, as the project configured it

   The default, #{:broken :suspicious}, is the feedback the research measured (report 7.1):
   no style. #{:error :warning} pushes everything the project's levels mark as a warning."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [formwork.kondo :as kondo]))

(defn level
  "A finding's level as clj-kondo reports it: :error, :warning or :info."
  [finding]
  (keyword (str (:level finding))))

(def broken-types
  #{:syntax :unresolved-symbol :unresolved-namespace :unresolved-var :unresolved-protocol-method
    :invalid-arity :type-mismatch :private-call :not-a-function
    :duplicate-map-key :duplicate-set-key :missing-map-value :unsupported-binding-form
    :namespace-name-mismatch :conflicting-alias :unknown-require-option :duplicate-case-test-constant
    :missing-body-in-when :missing-clause-in-try :unbound-destructuring-default
    :conflicting-fn-arity :unexpected-recur})

(def suspicious-types
  #{:unused-value :unused-binding :inline-def :redefined-var :misplaced-docstring
    :unreachable-code :unused-namespace :unused-referred-var :unused-private-var
    :redundant-call :duplicate-require :def-fn :condition-always-true})

(defn tier
  "What kind of problem a finding is: :broken, :suspicious or :style (see the namespace doc)."
  [finding]
  (let [t (keyword (:type finding))]
    (cond (or (broken-types t) (= :error (level finding))) :broken
          (suspicious-types t) :suspicious
          :else :style)))

(def default-report #{:broken :suspicious})

(def ^:private base-config
  ;; only the output: lint rules come from the project or clj-kondo's defaults. File names stay
  ;; as given, also where the project asks for absolute ones: `lint-users` goes by them
  "{:output {:format :json :canonical-paths false}}")

(def ^:private definitions-config
  ;; only the vars the text defines. Without :var-usages clj-kondo finds next to nothing
  ;; (v2026.12.07: no unresolved symbol, no wrong arity), so this is never the config of a lint
  "{:output {:format :json} :analysis {:var-usages false :namespace-usages false}}")

(def ^:private lock-tries
  "clj-kondo (v2026.12.07) waits about 1.5 s for its cache and then fails when another run still
   has it: checks of parallel tool calls, the first analysis of a large project, an editor."
  10)

(defn- run-kondo
  "Runs clj-kondo and returns its output, {:findings [..] :analysis {..}}; nil without clj-kondo
   or when the output cannot be read. Tries again while its cache is locked."
  [dir args stdin]
  (when-let [exe (kondo/executable)]
    (loop [tries lock-tries]
      (let [{:keys [out exit err]} @(apply p/process (cond-> {:out :string :err :string :in (or stdin "")}
                                                       dir (assoc :dir dir))
                                           exe args)]
        (cond
          (#{0 2 3} exit) (try (json/parse-string out true)
                               (catch Exception _ nil))
          (and (< 1 tries) (str/includes? (str err) "cache is locked")) (do (Thread/sleep (+ 20 (long (rand-int 200))))
                                                                            (recur (dec tries)))
          :else (throw (ex-info "clj-kondo failed" {:exit exit :err err})))))))

(defn- context
  "`project` is a project root path, or a map {:root r :config-dir d :cache-dir c} (see
   formwork.project/kondo-project). Returns [working-directory args]: clj-kondo runs in the
   project root, with the project's configuration directory when it has one. With `cache?` false
   it neither reads nor writes an analysis cache."
  [project & [{:keys [cache?] :or {cache? true}}]]
  (let [{:keys [root cache-dir config-dir]} (if (map? project) project {:root project})
        project-config (or config-dir (when root (let [d (fs/path root ".clj-kondo")] (when (fs/directory? d) (str d)))))
        ;; a bare root (library use): clj-kondo's usual place, .clj-kondo/.cache in the root
        cache (some-> (or cache-dir
                          (when project-config (fs/path project-config ".cache"))
                          (when root (fs/path root ".clj-kondo" ".cache")))
                      str)
        ;; clj-kondo (v2026.12.07) throws an NPE when a cache dir is given without a config
        ;; dir; a project without configuration gets an empty one next to formwork's cache,
        ;; which means clj-kondo's defaults
        config (or project-config
                   (when cache
                     (try (str (fs/create-dirs (fs/path cache ".." (str (fs/file-name cache) "-config"))))
                          (catch Exception _ nil))))
        ;; no place for the cache (formwork's state cannot be written): lint without one
        cache (when config cache)]
    [(some-> root str)
     (cond-> []
       (not cache?) (into ["--cache" "false"])
       (and cache? cache) (into ["--cache-dir" cache])
       config (into ["--config-dir" (str (fs/normalize config))]))]))

(defn lint-text
  "Lints source text as if it were the file `filename` (relative to the project root). With a
   `project` (root path or {:root :config-dir :cache-dir}), the project's configuration and
   analysis cache are used, which enables cross-namespace diagnostics."
  ([text filename] (lint-text text filename nil))
  ([text filename project]
   (let [[dir args] (context project)]
     (vec (:findings (run-kondo dir (concat ["--lint" "-" "--filename" (str filename) "--config" base-config] args) text))))))

(defn definitions
  "The vars `text` defines, as clj-kondo's var-definitions (:ns :name :private :macro
   :fixed-arities :varargs-min-arity :defined-by ..), or nil when they cannot be told. Neither
   reads nor writes an analysis cache."
  [text filename project]
  (let [[dir args] (context project {:cache? false})]
    (try (get-in (run-kondo dir (concat ["--lint" "-" "--filename" (str filename) "--config" definitions-config] args) text)
                 [:analysis :var-definitions])
         (catch Exception _ nil))))

(defn lint-users
  "The findings in the files `paths` when the file `filename` holds `text`. Only these files know
   of each other: no analysis cache is read or written, so the result depends on nothing else and
   leaves nothing behind. Paths are relative to the project root, or to `dir`."
  [text filename paths project & [dir]]
  (let [[root args] (context project {:cache? false})]
    (->> (run-kondo (or dir root)
                    (concat ["--lint" "-"] (map str paths) ["--filename" (str filename) "--parallel" "--config" base-config] args)
                    text)
         :findings
         (filterv (comp (set (map str paths)) :filename)))))

(defn lint-paths
  "Lints files/directories on disk. Also refreshes the analysis cache for those namespaces."
  [paths project]
  (let [[dir args] (context project)]
    (vec (:findings (run-kondo dir (concat ["--lint"] (map str paths) ["--config" base-config] args) nil)))))

(defn analyze!
  "Brings the analysis cache up to date for `paths` (files of the project), so that
   cross-namespace diagnostics (unresolved var in another namespace, wrong arity of a project
   function) work. Findings are not collected. Files go to clj-kondo in batches it analyses in
   parallel (and short enough for any command line)."
  [project paths]
  (let [[dir args] (context project)]
    (doseq [batch (partition-all 200 (map str paths))]
      (try (run-kondo dir (concat ["--lint"] batch ["--dependencies" "--parallel" "--config" base-config] args) nil)
           (catch Exception _ nil)))))

(defn analyze-classpath!
  "Adds the dependencies on `classpath` to the analysis cache (slow; `formwork snapshot --deps`)."
  [project classpath]
  (when-let [exe (and (seq classpath) (kondo/executable))]
    (let [[dir args] (context project)
          cache (second (drop-while #(not= "--cache-dir" %) args))]
      (p/shell (cond-> {:out :string :err :string :continue true} dir (assoc :dir dir))
               exe "--lint" classpath "--dependencies" "--parallel" "--cache-dir" cache))))

(defn- finding-key
  "Identity of a finding that survives line shifts: type + message."
  [f]
  [(:type f) (:message f)])

(defn union-findings
  "The findings of `a` and `b` as one `before` for new-findings: each finding as often as the
   text with more of it has it (a multiset union on type+message)."
  [a b]
  (let [ga (group-by finding-key a)
        gb (group-by finding-key b)]
    (vec (mapcat (fn [k] (let [x (get ga k) y (get gb k)] (if (>= (count x) (count y)) x y)))
                 (distinct (concat (map finding-key a) (map finding-key b)))))))

(defn new-findings
  "Findings in `after` that were not already present in `before` (multiset difference on
   type+message, so moving code around does not re-report old findings)."
  [before after]
  (let [budget (atom (frequencies (map finding-key before)))]
    (vec (remove (fn [f]
                   (let [k (finding-key f)]
                     (when (pos? (get @budget k 0))
                       (swap! budget update k dec)
                       true)))
                 after))))

(defn actionable
  "The findings `report` selects (by tier or level; default `default-report`), tagged with
   their :tier, broken first, in file order."
  [findings & [{:keys [report]}]]
  (let [report (or report default-report)]
    (->> findings
         (map #(assoc % :tier (tier %)))
         (filter #(or (report (:tier %)) (report (level %))))
         (sort-by (juxt #(case (:tier %) :broken 0 :suspicious 1 2) :row :col))
         vec)))

(defn label
  "error for what will not run, else clj-kondo's level (info is shown as style)."
  [finding]
  (if (= :broken (or (:tier finding) (tier finding)))
    "error"
    (case (level finding) :error "error" :warning "warning" "style")))

(defn format-finding [{:keys [row col message] :as finding}]
  (str "  " row ":" col " " (label finding) ": " message))

(defn format-findings
  "Compact text block for a tool result. Caps the list at `limit` lines."
  [findings & [{:keys [limit] :or {limit 12}}]]
  (when (seq findings)
    (let [shown (take limit findings)]
      (str (str/join "\n" (map format-finding shown))
           (when (> (count findings) limit)
             (str "\n  … and " (- (count findings) limit) " more"))))))
