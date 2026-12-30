(ns formwork.cli
  "Command-line interface: every formwork capability as a plain command, so that any agent
   harness can use it — through its shell tool, through hooks around its own edit tools, or
   through a thin extension. Output is the short text an agent should read; `--json` gives
   the same as data.

   Exit status: 0 nothing to do or done, 1 the agent has something to fix, 2 usage error,
   3 formwork itself failed (`formwork hook` exits 0 or 1 only: a harness may treat 2 as
   \"block the agent\")."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [formwork.callers :as callers]
            [formwork.check :as check]
            [formwork.config :as config]
            [formwork.files :as files]
            [formwork.format :as fmt]
            [formwork.forms :as forms]
            [formwork.guard :as guard]
            [formwork.kondo :as kondo]
            [formwork.proc :as proc]
            [formwork.project :as project]
            [formwork.repair :as repair]
            [formwork.repl :as repl]
            [formwork.runtime :as runtime]
            [formwork.state :as state]
            [formwork.testout :as testout]
            [formwork.verify :as verify]))

(def version (str/trim (slurp (io/resource "formwork/VERSION"))))

(def usage
  "formwork — deterministic help for agents (and people) editing Clojure

Checking changes
  formwork after-edit FILE [--before OLDFILE]   run after a tool edited FILE: fix unbalanced delimiters when
                                                that is safe, report problems the edit introduced
                                                (OLDFILE: its text before the edit; - for stdin)
  formwork snapshot [DIR] [--deps]              remember the state of all Clojure files (session start)
  formwork analyze                              bring clj-kondo's analysis cache up to date (session start
                                                does this, in the background for a large project)
  formwork after-command [DIR]                  same check for every file changed since the snapshot
  formwork verify [--force] [--deadline SEC] [--budget SEC]
                                                run after the last change of an agent turn: runs the tests if
                                                files changed since they last ran and reports what is new
                                                (newly failing / now passing, load errors, hangs). --budget:
                                                the caller can wait SEC at most; a longer run is abandoned
                                                unrecorded and budgeted runs are not tried again
  formwork verify --seen [--command CMD]        the agent has just seen a whole test run (its output on stdin):
                                                remember that instead of running the tests again; with
                                                --command, only if CMD ran the whole suite
  formwork hook [--verify batch|each|off] [--batch-budget SEC]
                                                adapter for Claude-Code-style command hooks (Claude Code,
                                                Qwen Code, Codex CLI): hook event JSON on stdin, hook
                                                output JSON on stdout (SessionStart, PostToolUse,
                                                PostToolUseFailure, PostToolBatch, Stop). --batch-budget:
                                                how long the harness waits for a hook between tool calls
  formwork check FILE...                        report only; changes nothing
  formwork fix FILE...                          only the delimiter repair

Reading and editing by form
  formwork outline PATH                         file: its forms, one per line; directory: its namespaces
  formwork replace-form FILE NAME               replace a top-level form; new code on stdin (or --code-file F)
  formwork insert-form FILE [--before NAME | --after NAME]    new top-level code on stdin

Running code (with the project's runtime: see `formwork doctor`)
  formwork eval [CODE] [--ns NS] [--timeout SEC]   evaluate in the project's persistent REPL (code as
                                                    argument or on stdin); changed files are reloaded first
  formwork test [all | NAMESPACE | NS/VAR]         run tests in a fresh process, condensed report
  formwork repl-stop                               stop the project's REPL

Attached evaluation (experimental, off by default; Linux and macOS; docs/attach.md)
  formwork attach [--to RUNTIME] [--hours N]       in a terminal: let agents evaluate in the project's
                                                    running process (one that reports and serves nREPL);
                                                    shows it, asks which agent sessions to admit, asks to confirm
  formwork attach --admit | --ack | --status | --off
                                                    admit more sessions; acknowledge an evaluation that may
                                                    still run; show the grants; revoke them
  formwork guard on | off | status                 JVM projects: the guard for every test run of this user,
                                                    however it is started (`clojure -M:test` in a shell, an
                                                    editor, CI): short failure reports, and hanging tests are
                                                    stopped with a report of what each thread waits for

Formatting (the project's formatter and configuration; layout changes only)
  formwork format [FILE...]                        format the top-level forms changed this session
  formwork format --all FILE...                    format whole files
  formwork format --project-command                run the project's own formatting command instead

Project and setup
  formwork doctor                                  what formwork found and what it will do, with sources
  formwork config [--json]                         the effective settings, each with its source
  formwork trust [--remove]                        let this project's .formwork.edn switch on automatic
                                                    verification (it runs the project's test command);
                                                    or trust folders: :trust in your config.edn, FORMWORK_TRUST
  formwork version                                 the installed version
  formwork setup                                   the only command that downloads: clj-kondo (Babashka's
                                                    pod registry) when there is none, and the formatter
                                                    library the project uses (Clojars)

Integration
  formwork mcp [--tools eval,test,outline,replace-form,insert-form,check]
                                                    MCP server on stdin/stdout

Common options: --project DIR (default: nearest project root above the current directory),
                --runtime jvm|bb|none|auto (default: from the project files; also FORMWORK_RUNTIME), --json")

(defn- parse-args
  "Splits args into positionals and options. `flags` are options without a value."
  [args flags]
  (loop [args args, pos [], opts {}]
    (if-let [a (first args)]
      (cond
        (and (str/starts-with? a "--") (contains? flags a)) (recur (rest args) pos (assoc opts (keyword (subs a 2)) true))
        (str/starts-with? a "--") (recur (drop 2 args) pos (assoc opts (keyword (subs a 2)) (second args)))
        :else (recur (rest args) (conj pos a) opts))
      [pos opts])))

(defn- emit
  "Prints a result and returns the exit status."
  [{:keys [json]} {:keys [text status] :as result}]
  (if json
    (println (json/generate-string (dissoc result :exit)))
    (when (seq (str text)) (println text)))
  (or (:exit result) (if (#{:unreadable :error :failed} status) 1 0)))

(defn- project-root
  "The project a command works on. With a file: the module the file belongs to (in a
   monorepo, the nearest directory with a project file above the file). Otherwise --project,
   else the project above the current directory."
  [opts & [path]]
  (cond
    path (project/root (fs/absolutize path))
    (:project opts) (project/root (:project opts))
    :else (project/root ".")))

(defn- outside-boundary
  "nil when formwork's own tools may act on `path`, else the sentence that refuses it. They act
   inside the repository that holds the project (else inside the project): a path given to an
   agent tool never leads them elsewhere."
  [opts path]
  (let [b (project/boundary (or (:project opts) "."))]
    (when-not (files/inside? b path)
      (str "formwork's tools work only inside the project (" b "); " path " is outside it."))))

(defn- rel [root path]
  (str (fs/relativize (fs/canonicalize root) (fs/canonicalize path))))

(defn- stdin-or [opts k]
  (or (:code opts)                                   ; given directly (MCP server)
      (if-let [f (get opts k)] (slurp f) (slurp *in*))))

;; ------------------------------------------------------------------ live loop (formwork.loop)

(defn- loop-fn
  "A function of formwork.loop, loaded on first use: a hook where no process of any project
   reports to formwork never loads it (about 25 ms in Babashka). Whatever goes wrong in the loop
   (a report file it cannot read, say) is noted on stderr and the step returns nil: the rest of
   the hook (checks, repairs, verification) never depends on it."
  [sym]
  (let [f (requiring-resolve (symbol "formwork.loop" (name sym)))]
    (fn [& args]
      (try (apply f args)
           (catch Exception e
             (binding [*out* *err*]
               (println (str "formwork: the live loop skipped a step (" (name sym) "): " (ex-message e))))
             nil)))))

(defn- loop-present?
  "Has any process ever reported here? One file-system check, without loading formwork.loop."
  []
  (fs/directory? (fs/path (state/base-dir) "loop")))

(defn- loop-settings [root opts]
  (let [cfg (:config (project/context root opts))]
    {:enabled (config/value cfg :loop/enabled)
     :wait-ms (config/value cfg :loop/wait-ms)
     :stop (config/value cfg :loop/stop)}))

(defn- loop-root
  "Where the live loop keeps what it knows of an agent session: the project (or monorepo root)
   the session works in."
  [opts]
  (project-root opts))

(defn- loop-on?
  "Does the live loop concern this call? It needs an agent session (the hook's session id, or
   --session), a process of the project that reports (one directory listing to find out), and
   :loop/enabled."
  [opts]
  (and (:session opts)
       (loop-present?)
       ((loop-fn 'active?) (loop-root opts))
       (:enabled (loop-settings (loop-root opts) opts))))

(defn- loop-after!
  "Records `changes` ([{:path :revs}]) and returns what the agent should hear about them, and
   about anything else that changed since its last hook (formwork.loop/after-change!)."
  [opts changes]
  (let [root (loop-root opts)]
    (if (seq changes)
      ((loop-fn 'after-change!) root (:session opts) changes (loop-settings root opts))
      ((loop-fn 'later!) root (:session opts)))))

(defn- attached-eval-on?
  "Did the user switch attached evaluation on: their own configuration or FORMWORK_TOOLS? Never
   the repository's configuration, and never a caller's --tools."
  [root opts]
  (contains? (config/value (:config (project/context root (dissoc opts :tools))) :tools) :attached-eval))

(defn- register-session!
  "Notes in the session registry that the session is active (formwork.loop/register!): wherever
   the loop has been used and is enabled, also before the project's application starts, so that
   a session opened first still counts when a pointer arrives. Attached evaluation needs the
   registry too: so also where it is switched on, or a process was attached (the grant store
   exists), with the live loop off or never used."
  [opts]
  (when (:session opts)
    (let [root (loop-root opts)
          loop? (and (loop-present?) (:enabled (loop-settings root opts)))
          attach? (and (not loop?)
                       (or (fs/exists? (fs/path (config/attach-dir) "attach.edn"))
                           (config/attached-eval-wanted?)))]
      (when (or loop? attach?)
        ((loop-fn 'register!) (:session opts) root
                              {:harness (:harness opts)
                               :label (or (:label opts) (System/getenv "FORMWORK_SESSION_LABEL"))
                               :procs ((loop-fn 'ancestry))
                               :started? (::session-start opts)
                               :key-hash (:key-hash opts)
                               :create? attach?})))))

(defn- join-notes [& notes] (not-empty (str/join "\n\n" (remove str/blank? notes))))

;; ------------------------------------------------------------------ checks

(defn- state-root
  "Where what formwork saw of `file` is kept: the session's root (the project, or the monorepo
   root, the agent works in) when it holds a snapshot and the file is inside it; otherwise the
   file's own project, as before sessions spanned modules."
  [opts file]
  (let [session (project/session-root (or (:project opts) "."))]
    (if (and session (project/snapshot? session) (files/inside? session file))
      session
      (project-root opts file))))

(defn after-edit [[file] opts]
  (cond
    (nil? file) {:text "usage: formwork after-edit FILE [--before OLDFILE|-]" :exit 2}
    (not (fs/exists? file)) {:text (str "File not found: " file) :status :error}
    (not (check/clojure-file? file)) {:status :skipped}
    :else
    (let [root (state-root opts file)
          loop? (loop-on? opts)
          abs (when loop? ((loop-fn 'canonical) file))
          agent-hash (when loop? ((loop-fn 'content-hash) abs))
          before (when-let [b (:before opts)] (if (= "-" b) (slurp *in*) (slurp b)))
          r (project/check-file! root (rel root file) (cond-> {} before (assoc :before before)))
          ;; the agent's text, then what formwork's repair made of it (the same when nothing);
          ;; nothing when the tool failed or left the file as it was: then the text on disk is
          ;; not the agent's, and a load of it is not the agent's to hear about
          change (when (and loop? (not (:unchanged? r)) (not (:tool-failed? opts)))
                   {:path abs :revs [{:hash agent-hash :by :agent} {:hash ((loop-fn 'content-hash) abs) :by :formwork}]})]
      {:status (:status r)
       :text (join-notes (:note r)
                         (callers/note (rel root file) (:elsewhere r))
                         (when (and change (not (:loop-defer opts))) (loop-after! opts [change])))
       :findings (:findings r)
       :elsewhere (:elsewhere r)
       :loop-changes (when change [change])})))

(def ^:private ran-before-fix "\n(The command ran before this fix; run it again if it loaded that file.)")

(defn after-command [[dir] opts]
  ;; `root` is where the session's snapshot is (the project, or a monorepo root); each changed
  ;; file is checked as part of its own module (formwork.project/check-file!)
  (let [root (project-root (cond-> opts dir (assoc :project dir)))
        loop? (loop-on? opts)
        changed (project/changes! root)
        _ (when (next changed)
            (try (project/refresh-analysis! root changed) (catch Exception _ nil)))
        checked (mapv (fn [{:keys [path old]}] [path (project/check-file! root path {:before old})]) (take 12 changed))
        ;; what a changed file's own check says is not said again as another change's doing
        place (juxt :row :col :type :message)
        own (into {} (for [[path r] checked] [path (set (map place (:findings r)))]))
        elsewhere (fn [r] (for [{:keys [path findings]} (:elsewhere r)
                                :let [fs (remove (comp (get own path #{}) place) findings)]
                                :when (seq fs)]
                            {:path path :findings fs}))
        results (for [[path r] checked
                      :let [caused (callers/note path (elsewhere r))]
                      :when (or (:note r) caused)]
                  {:path path :status (:status r)
                   :note (str/join
                          "\n"
                          (remove nil?
                                  [(when (:note r)
                                     (case (:status r)
                                       :unreadable (str/replace (:note r) "this file does" (str path " does"))
                                       :repaired (str path ": " (:note r) ran-before-fix)
                                       (:note r)))
                                   caused]))})
        ;; what the command wrote, then what formwork's repair made of it
        changes (when loop?
                  (vec (for [{:keys [path new]} (take 50 changed)
                             :let [abs ((loop-fn 'canonical) (fs/path root path))]]
                         ;; found changed after the command: maybe by it, maybe by the developer
                         {:path abs :revs [{:hash ((loop-fn 'text-hash) new) :by :command}
                                           {:hash ((loop-fn 'content-hash) abs) :by :formwork}]})))]
    {:status (cond (some #(= :unreadable (:status %)) results) :unreadable
                   (some #(= :repaired (:status %)) results) :repaired
                   :else :ok)
     :changed (mapv :path changed)
     :loop-changes changes
     :text (str (join-notes (str/join "\n" (map :note results))
                            (when (and loop? (not (:loop-defer opts))) (loop-after! opts changes))))}))

(defn snapshot [[dir] opts]
  (let [root (project-root (cond-> opts dir (assoc :project dir)))
        cp (when (:deps opts) (:classpath (project/classpath root (project/runtime root opts))))
        n (project/snapshot! root {:classpath cp})]
    {:status :ok :text (str "formwork: watching " n " Clojure files in " root) :files n}))

(defn check-files [files opts]
  (if (empty? files)
    {:text "usage: formwork check FILE..." :exit 2}
    (let [results (for [f files
                        :let [text (slurp f)
                              root (project-root opts f)
                              cfg (:config (project/context root opts))
                              r (check/change (merge {:path (rel root f) :old-text nil :new-text text :repair? false
                                                      :project (project/kondo-project root)
                                                      :lint? (boolean (config/value cfg :lint/enabled))
                                                      :report (config/value cfg :lint/report)}
                                                     (project/nesting-opts root cfg)))]]
                    {:path f :status (:status r) :note (:note r)})
          bad (filter :note results)]
      {:status (if (some #(= :unreadable (:status %)) results) :unreadable (if (seq bad) :failed :ok))
       :text (if (seq bad)
               (str/join "\n" (map #(str (:path %) ": " (str/replace (:note %) "this file does" "it does")) bad))
               (str (count files) " file" (when (not= 1 (count files)) "s") " checked: no problems"))})))

(defn fix-files [files _opts]
  (if (empty? files)
    {:text "usage: formwork fix FILE..." :exit 2}
    (let [results (for [f files
                        :let [text (slurp f) r (repair/repair text f)]]
                    (case (:status r)
                      :ok {:path f :status :ok}
                      :repaired (let [w (files/write-source! f text (:text r))]
                                  (if (= :written w)
                                    {:path f :status :repaired :note (check/repair-note (:text r) (:summary r) (:changes r))}
                                    {:path f :status :unreadable
                                     :note (str "not repaired: " (if (= :changed w) "the file changed while formwork read it" (:error w)))}))
                      :failed {:path f :status :unreadable
                               :note (str "cannot be repaired automatically — " (repair/describe (:error r)))}))]
      {:status (if (some #(= :unreadable (:status %)) results) :unreadable :ok)
       :text (str/join "\n" (for [r results] (str (:path r) ": " (or (:note r) "reads fine, nothing to fix"))))})))

;; ------------------------------------------------------------------ forms

(defn outline [[path] opts]
  (cond
    (nil? path) {:text "usage: formwork outline PATH" :exit 2}
    (not (fs/exists? path)) {:text (str "Path not found: " path) :status :error}
    (outside-boundary opts path) {:text (outside-boundary opts path) :status :error}
    (fs/directory? path)
    (let [root (str (fs/canonicalize path))
          files (sort (project/clojure-files root))]
      {:status :ok
       :text (if (empty? files)
               "No Clojure files found."
               (str/join
                "\n"
                (for [f (take 300 files)
                      :let [text (slurp (str (fs/path root f)))
                            lines (count (str/split-lines text))]]
                  (if (or (= "edn" (fs/extension f)) (repair/check text f))
                    (str f "  " lines " lines")
                    (let [idx (forms/index text)
                          ns-name (:name (first (filter #(= "ns" (:kind %)) idx)))
                          names (->> idx (remove :private?) (remove #(#{"ns" "comment" "declare"} (:kind %))) (keep :id) distinct)]
                      (str f "  " (when ns-name (str "(ns " ns-name ")  ")) lines " lines"
                           (when (seq names) (str ": " (str/join ", " (take 40 names)) (when (> (count names) 40) ", …")))))))))})
    :else {:status :ok :text (forms/outline (slurp path) {:path path})}))

(defn- form-edit
  "Applies a formwork.forms edit to FILE, then runs the same check as after-edit."
  [file opts f describe]
  (cond
    (nil? file) {:text "usage: see formwork --help" :exit 2}
    (not (fs/exists? file)) {:text (str "File not found: " file) :status :error}
    (outside-boundary opts file) {:text (outside-boundary opts file) :status :error}
    :else
    (let [root (state-root opts file)
          path (rel root file)
          before (slurp file)
          r (f before path)]
      (if (:error r)
        {:status :failed :text (:error r)}
        (let [w (files/write-source! file before (:text r))]
          (if-not (= :written w)
            {:status :failed :text (str "Nothing was changed: " (if (= :changed w) "the file changed while formwork was editing it." (:error w)))}
            (let [c (project/check-file! root path {:before before})
                  loop-note (when (loop-on? opts)
                              (let [abs ((loop-fn 'canonical) file)]
                                (loop-after! opts [{:path abs :revs [{:hash ((loop-fn 'text-hash) (:text r)) :by :agent}
                                                                     {:hash ((loop-fn 'content-hash) abs) :by :formwork}]}])))]
              {:status (if (= :unreadable (:status c)) :unreadable :ok)
               :text (str/join "\n" (remove nil? [(describe r)
                                                  (when (:repaired? r)
                                                    (str "Unbalanced delimiters in the new code were fixed automatically to match its indentation ("
                                                         (:repair-summary r) ", counted from the first line of the new code)."))
                                                  (:note c)
                                                  (callers/note path (:elsewhere c))
                                                  loop-note]))})))))))

(defn replace-form [[file name] opts]
  (if (nil? name)
    {:text "usage: formwork replace-form FILE NAME   (new code on stdin or --code-file F)" :exit 2}
    (let [code (stdin-or opts :code-file)]
      (form-edit file opts
                 (fn [text path] (forms/replace-form text name code {:path path}))
                 (fn [r] (str "Replaced " (:kind (:form r)) " " (:id (:form r)) " in " file
                              " (was lines " (:start-line (:form r)) "–" (:end-line (:form r)) ")."))))))

(defn insert-form [[file] opts]
  (let [code (stdin-or opts :code-file)]
    (form-edit file opts
               (fn [text path] (forms/insert-form text code {:before (:before opts) :after (:after opts) :path path}))
               (fn [r] (str "Inserted at line " (:line r) " of " file ".")))))

;; ------------------------------------------------------------------ eval / test

(defn eval-code [[code] opts]
  (let [code (or code (slurp *in*))
        root (project-root opts)
        fix (repair/repair code)
        code' (if (= :repaired (:status fix)) (:text fix) code)]
    (cond
      (str/blank? code) {:text "usage: formwork eval CODE   (or code on stdin)" :exit 2}
      (= :failed (:status fix))
      {:status :failed :text (str "The code was not evaluated: " (repair/describe (:error fix)) ".")}
      :else
      (let [daemon (project/ensure-daemon! root (project/runtime root opts))]
        (if (:error daemon)
          {:status :error :text (:error daemon)}
          (let [timeout-s (min (or (some-> (:timeout opts) parse-long) 30) 600)
                r (project/request! root daemon (cond-> {:op :eval :code code' :timeout-ms (* 1000 timeout-s)}
                                                  (:ns opts) (assoc :ns (:ns opts)))
                                    (* 1000 (+ timeout-s 15)))
                resp (:response r)
                notes (remove nil? [(:note daemon)
                                    (when (= :repaired (:status fix))
                                      (str ";; note: unbalanced delimiters in the code were fixed before evaluation ("
                                           (:summary fix) ")"))])
                text (fn [body] (str/join "\n" (concat notes [body])))]
            (cond
              (:timeout r) {:status :failed
                            :text (text (str "Evaluation timed out after " timeout-s
                                             " seconds. The REPL was stopped; definitions made in it are lost."))}
              (:dead r) {:status :failed
                         :text (text "The REPL process exited during evaluation; it will be restarted on the next call.")}
              (:fatal resp) {:status :error :text (text (str "REPL error: " (:fatal resp)))}
              (:stuck resp) (do (project/stop-daemon! root)
                                {:status :failed
                                 :text (text (str (repl/format-eval resp nil)
                                                  "\nThe code kept running after it was interrupted, so the REPL was stopped;"
                                                  " definitions made in it are lost."))})
              :else {:status (if (or (some :error (:results resp)) (seq (get-in resp [:refresh :errors]))) :failed :ok)
                     :text (text (repl/format-eval resp nil))})))))))

(defn attach-cmd
  "`formwork attach`: grants agents evaluation in the project's running process (formwork.attach)."
  [_ opts]
  (let [root (loop-root opts)
        opts (cond-> opts (:to opts) (assoc :runtime (:to opts)) (not (:to opts)) (dissoc :runtime))
        f (cond (:off opts) 'revoke! (:admit opts) 'admit-more! (:ack opts) 'acknowledge! (:status opts) nil :else 'attach!)]
    (if f
      ((requiring-resolve (symbol "formwork.attach" (name f))) root opts)
      {:status :ok :text (str/join "\n" ((requiring-resolve 'formwork.attach/status-lines) root))})))

(defn attached-eval
  "`formwork attached-eval`: evaluates in the attached process for formwork's Pi extension, which
   sends {\"code\": …, \"key\": …} on stdin: the key is its process's secret, whose hash it
   registered with the session (formwork.attach/identify-session). Agents use the
   clj_attached_eval tool."
  [_ opts]
  (let [{:keys [code key]} (try (json/parse-string (slurp *in*) true) (catch Exception _ nil))
        root (loop-root opts)]
    (if-not (attached-eval-on? root opts)
      {:status :failed :outcome :refused
       :text "Not evaluated: attached evaluation is not switched on (`:attached-eval` in your own configuration or FORMWORK_TOOLS; docs/attach.md)."}
      (let [who ((requiring-resolve 'formwork.attach/identify-session) {:session (:session opts) :key key})]
        ((requiring-resolve 'formwork.attached/run) root code who
         {:ns (:ns opts) :runtime (:to opts) :timeout (:timeout opts)
          :admit-confirmed (:admit-confirmed opts) :confirm-check (:confirm-check opts)})))))

(defn run-tests [[target] opts]
  (let [root (project-root opts)
        timeout-s (min (or (some-> (:timeout opts) parse-long) 300) 1800)
        plan (project/test-command (project/context root opts) (or target "all"))
        result (when-let [cmd (:command plan)]
                 (proc/run root cmd {:timeout-ms (* 1000 (+ timeout-s 20))
                                     :env {"FORMWORK_TEST_DEADLINE_S" (str timeout-s)}}))]
    (cond
      (:error plan)
      {:status :error :text (:error plan)}
      (:error result)
      {:status :error :text (:error result)}
      (:timed-out? result)
      {:status :failed :text (str "The test run timed out after " timeout-s " seconds.")}
      :else
      (let [{:keys [text pass?]} (testout/compact (:out result) {:exit (:exit result)})]
        ;; a whole-suite result is what `formwork verify` would have told the agent
        (when (contains? #{"" "all"} (str/lower-case (str/trim (str target))))
          (when-let [seen (verify/seen-run text)]
            (let [tested (project/test-stamps root)]
              (project/update-verify-state! root #(merge (select-keys % [:disabled :budget-exceeded]) {:tested tested} seen)))))
        {:status (if pass? :ok :failed) :text text}))))

(defn- remember-seen-run!
  "The agent has just seen `output` of a test run it started itself: when that was the whole
   suite (with `command` given: only if the command says so — `clojure -M:test`, `bb test` or
   the project's own test command), it is what `verify` would have told the agent, so the
   tests need not run again for the same files."
  [root output command]
  (when (or (nil? command)
            (verify/full-suite-command? command
                                        [(str/join " " (config/value (:config (project/context root)) :test/command))]))
    (when-let [seen (verify/seen-run output)]
      (let [tested (project/test-stamps root)]
        (project/update-verify-state! root #(merge (select-keys % [:disabled :budget-exceeded]) {:tested tested} seen))))))

(def ^:private verify-too-slow-ms 45000)

(defn- verify-module
  "verify for one module (see verify-cmd)."
  [root opts]
  (let [state (project/read-verify-state root)
        now (project/test-stamps root)
        deadline-s (min (or (some-> (:deadline opts) parse-long) 60) 1800)
        ;; --budget S: the caller (a hook with a time limit) can wait S seconds at most. A run
        ;; that needs longer is abandoned WITHOUT being recorded, and budgeted runs are not
        ;; tried again; an unbudgeted call (end of the turn) still runs the tests.
        budget-s (some-> (:budget opts) parse-long)
        plan (delay (project/test-command (project/context root opts) "all"))
        changed (for [[rel st] now :when (and (not= st (get (:tested state) rel))
                                              (not (some #{rel} project/config-file-names)))]
                  rel)
        unreadable (delay (vec (for [rel changed
                                     :let [f (fs/path root rel)
                                           err (when (and (check/clojure-file? rel) (fs/exists? f))
                                                 (repair/check (slurp (str f)) rel))]
                                     :when err]
                                 [rel (repair/describe err)])))]
    (cond
      ;; no tests, or no runtime for them: nothing to verify (`formwork doctor` says why)
      (:error @plan) {:status :skipped :reason (:error @plan)}
      (and (:disabled state) (not (:force opts))) {:status :skipped}
      (and budget-s (:budget-exceeded state)) {:status :skipped}
      (and (= now (:tested state)) (not (:force opts))) {:status :skipped}
      ;; a file that does not read is reported by after-edit / after-command; the tests cannot
      ;; add to that. The caller gets the names, for the cases where nobody reported it.
      (seq @unreadable) {:status :skipped :unreadable @unreadable}

      :else
      (let [t0 (System/nanoTime)
            result (proc/run root (:command @plan)
                             {:timeout-ms (* 1000 (or budget-s (+ deadline-s 20)))
                              ;; paths in reports relative to where the agent works
                              :env {"FORMWORK_TEST_DEADLINE_S" (str deadline-s)
                                    "FORMWORK_REPORT_ROOT" (str (or (:report-root opts) root))}})
            timed-out? (boolean (:timed-out? result))
            ms (/ (- (System/nanoTime) t0) 1e6)]
        (if (and timed-out? budget-s)
          (do (project/update-verify-state! root #(assoc % :budget-exceeded budget-s))
              {:status :skipped :budget-exceeded true :ms (Math/round (double ms))
               :text (str "(The tests take longer than " budget-s " s, so they are not run after every change here. "
                          "Run them yourself when you need them; they are run once more when you finish.)")})
          (let [slow? (or timed-out? (> ms verify-too-slow-ms))
                r (verify/report (if timed-out? "" (str (:out result) (:error result))) state
                                 {:timed-out? timed-out? :deadline-s deadline-s :exit (:exit result)})]
            (project/update-verify-state! root #(merge (select-keys % [:names :keys :shown :budget-exceeded])
                                                       {:tested now}
                                                       (when slow? {:disabled :slow})
                                                       (when (:names r) (select-keys r [:names :keys :shown]))))
            {:status (if (= :pass (:status r)) :ok :failed)
             :verify (:status r)
             :ms (Math/round (double ms))
             :text (str (:note r)
                        (when slow? "\n(The test suite takes too long to be run automatically; from now on run it yourself when needed.)"))}))))))

(defn verify-cmd
  "Runs the tests when Clojure files changed since the agent last saw a whole test run, and
   reports what is new (formwork.verify). Meant for the end of an agent turn. In a monorepo
   every module with changes runs its own test command."
  [_ opts]
  (let [root (project-root opts)]
    (if (:seen opts)
      (do (remember-seen-run! root (slurp *in*) (:command opts))
          {:status :ok})
      ;; --project names one project; the hooks pass the session's root, whose modules are
      ;; all verified (a monorepo root has no tests of its own)
      (let [mods (if (and (:project opts) (not (:modules opts))) [root] (project/modules root))
            all (vec (for [m mods] (assoc (verify-module m (assoc opts :report-root root)) :module m)))
            ran (filterv #(not= :skipped (:status %)) all)
            label (fn [{:keys [module text]}]
                    (if (and (> (count mods) 1) (seq text))
                      (str "[" (let [r (str (fs/relativize root module))] (if (= "" r) "." r)) "] " text)
                      text))]
        (if (seq ran)
          {:status (if (some #(= :failed (:status %)) ran) :failed :ok)
           :verify (:verify (first ran))
           :ms (reduce + (keep :ms ran))
           :text (str/join "\n\n" (keep #(not-empty (label %)) ran))}
          (cond-> {:status :skipped}
            (some :unreadable all) (assoc :unreadable (vec (mapcat :unreadable all)))
            (some :budget-exceeded all) (assoc :budget-exceeded true
                                               :text (some #(when (:budget-exceeded %) (:text %)) all))))))))

(defn guard-cmd [[action] _opts]
  (case action
    "on" (let [{:keys [deps-file dir changed?]} (guard/install!)]
           {:status :ok :text (str (if changed? "JVM guard switched on: " "JVM guard is already on: ")
                                   deps-file " -> " dir)})
    "off" (let [{:keys [deps-file changed?]} (guard/uninstall!)]
            {:status :ok :text (if changed? (str "JVM guard switched off (" deps-file ").") "JVM guard was not on.")})
    "status" (let [{:keys [installed? deps-file dir]} (guard/status)]
               {:status :ok :text (if installed? (str "on: " deps-file " -> " dir) (str "off (" deps-file ")"))})
    {:text "usage: formwork guard on | off | status" :exit 2}))

(defn- effective
  "The settings of a context with their sources, for doctor and config."
  [{:keys [config]}]
  (into (sorted-map)
        (for [[k {:keys [value source file trusted-by]}] config]
          [(str (when (namespace k) (str (namespace k) "/")) (name k))
           (cond-> {:value (cond (set? value) (vec (sort value))
                                 (keyword? value) (name value)
                                 :else value)
                    :source (name source)}
             file (assoc :file file)
             trusted-by (assoc :trusted-by (config/describe-trust trusted-by)))])))

(defn- formatter-status
  "{:formatter :installation :available? :why :config :command :source} for a context."
  [{:keys [root inventory config]}]
  (let [formatter (config/value config :format/formatter)
        found (get-in inventory [:formatters formatter])
        inst (project/formatter-installation root config)
        avail (when (#{:cljfmt :zprint} formatter) (fmt/available? inst))]
    {:formatter formatter
     :installation inst
     :available? (boolean (:ok avail))
     :why (:error avail)
     :config (:config found)
     :evidence (:evidence found)
     :command (config/value config :format/command)
     :source (get-in config [:format/formatter :source])}))

(declare doctor-project)

(defn- installation-lines
  "Which formwork this is, and whether a shell would run another one: a `formwork` earlier on
   the PATH (an old checkout, a research-era copy) is what the agent's shell commands reach,
   while the harness's hooks run the installation they belong to. Nothing is executed."
  []
  (let [home (some-> (System/getProperty "babashka.config") fs/parent)
        own (some-> home (fs/path "bin" "formwork"))
        canon #(try (str (fs/canonicalize %)) (catch Exception _ (str %)))
        on-path (fs/which "formwork")]
    ["" (str "Installation: formwork " version (when home (str " in " home)))
     (str "  `formwork` on the PATH: "
          (cond (nil? on-path) "none"
                (and own (= (canon own) (canon on-path))) "this installation"
                :else (str on-path (when (not= (str on-path) (canon on-path)) (str " -> " (canon on-path)))
                           " is ANOTHER installation: commands typed in a shell, the agent's included, run"
                           " that one; the hooks run this one. Remove or replace it if it is stale.")))]))

(defn doctor
  "What formwork found for this project and on this machine, and what it will do."
  [_ opts]
  (let [root (project-root opts)
        modules (when-not (seq (:markers (project/inventory root))) (project/modules-below root))]
    (cond
      (seq (:markers (project/inventory root)))
      (doctor-project opts)

      (seq modules)
      {:status :ok
       :text (str "Project: monorepo root (no project file of its own)\nRoot: " root "\n"
                  "Projects below it: " (str/join ", " (map #(rel root %) modules)) "\n\n"
                  "Changes in all of them are checked from here, each with its own configuration, and\n"
                  "verification runs the tests of the projects that changed. `formwork doctor` in one of them\n"
                  "says what formwork found there (runtime, tests, formatter).\n"
                  (str/join "\n" (installation-lines)) "\n\n"
                  "Status: active (monorepo root)")}

      :else
      {:status :ok
       :text (str "Project: none\nRoot: " root "\n\n"
                  "Not a Clojure project: no deps.edn, bb.edn, project.clj (with defproject) or shadow-cljs.edn\n"
                  "here or in a directory above it, and no projects below it in this repository. Formwork's\n"
                  "hooks and tools do nothing here (a Clojure file an agent edits is still checked).\n"
                  (str/join "\n" (installation-lines)) "\n\n"
                  "Status: inactive")})))

(def ^:private hook-mb
  "Above this many MB, a check of one change (up to about 8 s per MB) may outlast the 300 s the
   edit hooks are given (hooks/hooks.json, the adapters)."
  30)

(defn- large-files-text
  "\"too large to follow (4 MB or more): a (5.2 MB), b (4.1 MB)\"."
  [big max-bytes]
  (str "too large to follow (" (files/describe-size max-bytes) " or more): "
       (str/join ", " (for [[rel size] (take 5 big)] (str rel " (" (files/describe-size size) ")")))
       (when (> (count big) 5) (str " and " (- (count big) 5) " more"))))

(defn- large-files-advice
  "What the user can do about the files `big` (largest first): split them, or raise the limit
   to just above the largest and accept slower checks, while that still fits a hook's time."
  [big]
  (let [it (if (= 1 (count big)) "it" "them")
        mb (inc (quot (second (first big)) 1000000))]
    (if (<= mb hook-mb)
      (str "Split " it " into smaller files, or raise the limit and accept slower checks (up to about 8 s per MB "
           "for each change): " (pr-str {:files {:max-mb mb}}) " in .formwork.edn or " (config/user-config-file) ".")
      (str "Split " it " into smaller files: above " hook-mb " MB a check may take longer than a hook may run."))))

(defn- doctor-project [opts]
  (let [root (project-root opts)
        {:keys [inventory config runtime] :as ctx} (project/context root opts)
        rel (fn [p] (when p (let [r (str (fs/relativize root p))] (if (str/starts-with? r "..") (str p) r))))
        src (fn [k] (let [{:keys [source file trusted-by]} (get config k)]
                      (str (name source) (when file (str " (" (rel file)
                                                         (when trusted-by (str "; trusted by " (config/describe-trust trusted-by)))
                                                         ")")))))
        project-file (get-in inventory [:formwork-config :file])
        trust-setting (config/trust-setting)
        kondo-found (kondo/locate)
        kondo-dir (get-in inventory [:kondo :config-dir])
        f (formatter-status ctx)
        test-plan (project/test-command ctx "all")
        rt-missing (when-not (= :none (:id runtime)) (runtime/missing runtime))
        lint? (and (config/value config :lint/enabled) (not (:disabled kondo-found)))
        on-off #(if % "enabled" "disabled")
        lines
        (concat
         [(str "Project: " (:name inventory))
          (str "Root: " root
               (when (and (:repo-root inventory) (not= (:repo-root inventory) root))
                 (str " (module of " (:repo-root inventory) ")")))
          ""
          (str "Runtime: " (runtime/labels (:id runtime)) " — " (:why runtime))
          (str "  " (or (runtime/tools-line root runtime) "nothing is run"))]
         (when rt-missing [(str "  unavailable: " rt-missing)])
         [""
          "Linter: clj-kondo"
          (str "  Config: " (if kondo-dir
                              (str (rel (or (get-in inventory [:kondo :config-file]) kondo-dir))
                                   (when (seq (get-in inventory [:kondo :imports]))
                                     (str " + " (count (get-in inventory [:kondo :imports])) " imported")))
                              "none (clj-kondo's defaults)"))
          (str "  Source: " (if kondo-dir "project" "default"))
          (str "  Executable: " (cond (:disabled kondo-found) (str "off (" (:source kondo-found) ")")
                                      kondo-found (str (:path kondo-found) " (" (:source kondo-found) ")")
                                      :else "not installed: run `formwork setup` (diagnostics are off until then)"))
          ""
          (str "Formatter: " (name (:formatter f)))
          (str "  Config: " (or (rel (:config f)) (when (seq (:evidence f)) (str/join ", " (:evidence f))) "none (standard settings)"))]
         (when (:command f) [(str "  Command: " (str/join " " (:command f)) " (whole project, on request)")])
         [(str "  Source: " (src :format/formatter))]
         (let [inst (:installation f)]
           (when (#{:executable :library} (:kind inst))
             (concat
              [(str "  Installation: " (fmt/describe-installation inst)
                    (when (and (= :executable (:kind inst)) (:path inst))
                      (str " (" (or (some->> (fmt/program-version inst) (str "version ")) "version unknown") ")")))]
              (for [{:keys [deps source]} (:also inst)]
                (str "  Also declared: " (str/join " " (map (fn [[l {v :mvn/version}]] (str l " " v)) deps)) " (" source ")")))))
         (when-let [{:keys [value file]} (get-in config [:format/executable :untrusted])]
           [(str "  Program " (pr-str value) " in " (rel file) ": ignored until you trust that file (`formwork trust`)")])
         [(str "  Available: " (if (:available? f) "yes" (str "no — " (:why f))))
          ""
          "Verification:"
          (str "  Command: " (if (:command test-plan)
                               (str/join " " (map #(if (str/includes? % (str (project/state-path root))) (str "…/" (fs/file-name %)) %)
                                                  (:command test-plan)))
                               (str "none — " (:error test-plan))))]
         (when (:source test-plan) [(str "  Source: " (:source test-plan))])
         [""
          "Formwork:"
          "  Delimiter repair: enabled"
          (str "  Incremental diagnostics: " (on-off lint?)
               (when lint? (str " (pushed: " (str/join ", " (map name (sort (config/value config :lint/report)))) ")")))
          (str "  Formatter available: " (if (:available? f) "yes" "no"))
          (str "  Automatic formatting: " (let [a (config/value config :format/auto)] (if (= :off a) "disabled" (name a)))
               " (" (src :format/auto) ")")
          (str "  Automatic verification: " (let [a (config/value config :verify/auto)] (if (= :off a) "disabled" (name a)))
               " (" (src :verify/auto) ")"
               (when-let [{:keys [value file]} (get-in config [:verify/auto :untrusted])]
                 (str "\n    " (rel file) " asks for " (pr-str {:verify {:auto value}})
                      ", which runs the project's test command automatically: `formwork trust` allows it")))]
         (when trust-setting
           [(str "  Trusted folders: " (let [folders (:folders trust-setting)]
                                         (cond (= :all folders) "all projects"
                                               (seq folders) (str/join ", " folders)
                                               :else "none"))
                 " (" (if (= :invocation (:source trust-setting)) (:variable trust-setting) (:file trust-setting)) ")"
                 (when (seq (:ignored trust-setting))
                   (str "; ignored, not absolute paths: " (str/join ", " (map pr-str (:ignored trust-setting))))))])
         (when-let [t (config/trust-of project-file)]
           [(str "  Trust: " (rel project-file) " is trusted by " (config/describe-trust t))])
         (when (and (map? (get-in inventory [:formwork-config :config]))
                    (contains? (get-in inventory [:formwork-config :config]) :trust))
           [(str "  " (rel project-file) " sets :trust, which is ignored there: only your own configuration or FORMWORK_TRUST trusts a project")])
         [(str "  Execution safeguards: " (case (:id runtime)
                                            :jvm "enabled (deadline, stall report, bounded printing) for formwork's runs and `clojure -M:test`"
                                            :bb "enabled (deadline, bounded printing)"
                                            :lein "deadline only (no guard inside Leiningen's JVM)"
                                            "not applicable"))
          (str "  Agent tools: " (let [t (config/value config :tools)] (if (seq t) (str/join ", " (map name (sort t))) "none")))
          (str "  Live loop: " (if (config/value config :loop/enabled)
                                 (str "enabled (wait " (config/value config :loop/wait-ms) " ms after an edit; at Stop: "
                                      (name (config/value config :loop/stop)) ")")
                                 "disabled")
               " (" (src :loop/enabled) ")")]
         (let [mb (config/value config :files/max-mb)]
           [(str "  Followed files: smaller than " (files/describe-size (project/max-bytes root)) " (" (src :files/max-mb) ")"
                 (when (> mb hook-mb)
                   (str "; a change to a file above " hook-mb " MB may take longer to check than the 300 s a hook may run")))])
         (when-let [big (seq (project/oversized root))]
           [(str "  Not followed, " (large-files-text big (project/max-bytes root)) "; only an edit tool's change to "
                 (if (= 1 (count big)) "it" "one") " is checked. " (large-files-advice big))])
         ((loop-fn 'doctor-lines) root)
         ;; files and the operating system's tables only: doctor connects to nothing
         ;; formwork.attach is loaded only where attached evaluation is used (the same file as
         ;; formwork.attach/grants-file, without loading it)
         (when (or (contains? (config/value config :tools) :attached-eval)
                   (fs/exists? (fs/path (config/attach-dir) "attach.edn")))
           ((requiring-resolve 'formwork.attach/status-lines) root))
         (when (seq (config/ambiguities inventory))
           (concat ["" "Decided by rule:"] (map #(str "  " %) (config/ambiguities inventory))))
         (when (seq (:docs inventory))
           ["" (str "Documentation found (read by people and agents, never run): " (str/join ", " (:docs inventory)))])
         (when (seq (:unreadable inventory))
           ["" (str "Could not read: " (str/join ", " (:unreadable inventory)))])
         (installation-lines)
         [""
          (str "Status: " (let [todo (cond-> []
                                       (and lint? (not kondo-found)) (conj "clj-kondo")
                                       (and (= :library (:kind (:installation f))) (not (:available? f))) (conj (name (:formatter f))))]
                            (if (seq todo)
                              (str "ready; run `formwork setup` to add " (str/join " and " todo))
                              "ready")))])]
    {:status :ok
     :runtime (name (:id runtime))
     :settings (effective ctx)
     :text (str/join "\n" lines)}))

(defn config-cmd
  "The effective configuration as data (for adapters): settings with their sources."
  [_ opts]
  (let [root (project-root opts)
        ctx (project/context root opts)]
    {:status :ok
     :root root
     :clojure-project (boolean (seq (get-in ctx [:inventory :markers])))
     ;; a monorepo root without a project file: the projects below it, relative to it
     :modules (if (seq (get-in ctx [:inventory :markers]))
                []
                (mapv #(rel root %) (project/modules-below root)))
     :runtime (name (get-in ctx [:runtime :id]))
     :settings (effective ctx)
     :text (str/join "\n" (for [[k {:keys [value source file trusted-by]}] (effective ctx)]
                             (str k " = " (pr-str value) "   (" source (when file (str ": " file))
                                  (when trusted-by (str "; trusted by " trusted-by)) ")")))}))

(defn- installation-note
  "How `formwork format` names an installation after the formatter; nil for formwork's own
   library."
  [{:keys [kind origin command source deps]}]
  (case [kind origin]
    [:executable :path] (str "the " (first command) " program on the PATH")
    [:executable :configured] (str "`" (str/join " " command) "` (" source ")")
    [:library :declared] (str (str/join " " (map (fn [[l {v :mvn/version}]] (str l " " v)) deps)) " (" source ")")
    nil))

(defn format-cmd
  "Formats changed top-level forms with the project's formatter (formwork.format). Each file
   is formatted by its module's installation; the first file's module decides whether
   formatting can start, so a monorepo root's own installation is never loaded for nothing."
  [files opts]
  (let [root (project-root opts)
        ctx (project/context root opts)
        formatter (config/value (:config ctx) :format/formatter)]
    (if (:project-command opts)
      ;; the project's own whole-project command, only when asked for explicitly
      (if-let [cmd (config/value (:config ctx) :format/command)]
        (let [r (proc/run root cmd {:timeout-ms 120000})]
          (cond
            (:error r) {:status :error :text (:error r)}
            (:timed-out? r) {:status :failed :text (str "`" (str/join " " cmd) "` did not finish within 120 s.")}
            :else
            {:status (if (zero? (:exit r)) :ok :failed)
             :text (str "Ran `" (str/join " " cmd) "` (exit " (:exit r) ")"
                        (when-let [out (not-empty (str/trim (:out r)))]
                          (str ":\n" (str/join "\n" (take-last 20 (str/split-lines out))))))}))
        {:status :error :text "The project declares no formatting command (bb.edn task, Makefile target or package.json script)."})
      (let [targets (if (seq files)
                      (map #(rel root (fs/absolutize %)) files)
                      (for [{:keys [path]} (project/changes-since-baseline root)] path))
            outside (first (keep #(outside-boundary opts %) files))
            formattable? (fn [path]
                           (let [f (fs/path root path)]
                             (and (fs/exists? f) (check/clojure-file? path) (not= "edn" (fs/extension f)))))
            ;; each module's own installation (a version it declares); loading one library
            ;; version rules out another in this process, so only modules being formatted count
            installation-of (memoize (fn [module] (project/formatter-installation module (:config ctx) formatter)))
            first-inst (delay (installation-of (str (or (some->> (first (filter formattable? targets)) (fs/path root) project/root)
                                                        root))))
            avail (delay (fmt/available? @first-inst))]
        (cond
          outside {:status :error :text outside}
          (:error @avail) {:status :error :text (:error @avail)}
          (empty? targets) {:status :ok :text "Nothing to format: no Clojure file changed in this session."}
          :else
          (let [results
                (for [path targets
                      :let [f (fs/path root path)]
                      :when (formattable? path)
                      :let [text (slurp (str f))
                            module (project/root f)
                            base (project/baseline root path)
                            inst (installation-of (str module))
                            missing (:error (fmt/available? inst))
                            r (cond
                                (repair/check text path) {:unreadable true}
                                missing {:not-written missing}
                                :else
                                (fmt/format-text text {:formatter formatter
                                                       :installation inst
                                                       :root module
                                                       :formatter-config (get-in (project/inventory module) [:formatters formatter :config])
                                                       :baseline (if (or (:all opts) (= ::project/none base)) nil base)}))]]
                  (if (and (:text r) (not= text (:text r)))
                    (let [w (project/write-source! root path text (:text r))]
                      (cond-> (assoc r :path path :inst inst)
                        (not= :written w) (assoc :formatted [] :skipped [] :not-written (if (= :changed w) "the file changed while formwork formatted it" (:error w)))))
                    (assoc r :path path :inst inst)))
                results (doall results)
                _ (when (loop-on? opts)
                    (doseq [{:keys [path formatted not-written]} results
                            :when (and (seq formatted) (not not-written))
                            :let [abs ((loop-fn 'canonical) (fs/path root path))]]
                      ((loop-fn 'record!) (loop-root opts) (:session opts) abs [{:hash ((loop-fn 'content-hash) abs) :by :formwork}])))
                lines (for [{:keys [path formatted skipped unreadable not-written inst]} results
                            :when (or unreadable not-written (seq formatted) (seq skipped))]
                        (str path ": "
                             (cond unreadable "does not read as Clojure; not formatted (fix the delimiters first)"
                                   not-written (str "not formatted: " not-written)
                                   (seq formatted) (str "formatted " (count formatted) " form" (when (> (count formatted) 1) "s")
                                                        " (lines " (str/join ", " (map #(if (= (:line %) (:end-line %)) (str (:line %)) (str (:line %) "–" (:end-line %))) formatted))
                                                        ")"
                                                        ;; another module, another installation
                                                        (when (not= inst @first-inst)
                                                          (str " with " (or (installation-note inst) "formwork's own library"))))
                                   :else "nothing to change")
                             (when (seq skipped)
                               ;; one entry per reason: an invalid formatter configuration fails every form alike
                               (str "; left as they were: "
                                    (str/join "; " (for [[why forms] (group-by :why skipped)]
                                                     (str (if (next forms) "lines " "line ") (str/join ", " (map :line forms))
                                                          " — " why)))))))]
            {:status :ok
             :text (if (seq lines)
                     (str "With " (fmt/describe-formatter formatter {:formatter-config (get-in (:inventory ctx) [:formatters formatter :config])})
                          (some->> (installation-note @first-inst) (str ", "))
                          ":\n"
                          (str/join "\n" lines))
                     "Already formatted: nothing changed.")}))))))

(defn setup
  "The only command that downloads anything: clj-kondo (through Babashka's pod registry) when
   there is none, and the formatter library the project uses (from Clojars). It never changes
   the project."
  [_ opts]
  (let [found (kondo/locate)
        kondo-line (cond
                     (:disabled found) [:ok "clj-kondo: switched off (FORMWORK_CLJ_KONDO=none)"]
                     found [:ok (str "clj-kondo: " (:path found) " (" (:source found) ")")]
                     :else (if-let [path (kondo/install!)]
                             [:ok (str "clj-kondo " kondo/pinned-version ": fetched to " path)]
                             [:error (str "clj-kondo could not be fetched through Babashka's pod registry. Install it from "
                                          "https://github.com/clj-kondo/clj-kondo, or set FORMWORK_CLJ_KONDO to its path.")]))
        root (project-root opts)
        cfg (if (seq (:markers (project/inventory root)))
              (:config (project/context root opts))
              {:format/formatter {:value (:format/formatter config/defaults) :source :default}})
        inst (project/formatter-installation root cfg)
        what (fn [] (str " (" (fmt/describe-installation inst) ")"))
        fmt-line (cond
                   (= :none (:kind inst)) [:ok "formatter: switched off"]
                   (= :executable (:kind inst)) (if (:path inst)
                                                  [:ok (str (name (:formatter inst)) ": nothing to fetch" (what))]
                                                  [:error (:missing inst)])
                   (fmt/installed? inst) [:ok (str (name (:formatter inst)) ": installed" (what))]
                   :else (let [there? (fmt/in-local-repository? inst)
                               r (fmt/install! inst)]
                           (if (= :ok r)
                             [:ok (str (name (:formatter inst))
                                       (if there? ": set up, from your local Maven repository" ": fetched from Clojars")
                                       (what))]
                             [:error r])))
        lines [kondo-line fmt-line]]
    {:status (if (some #(= :error (first %)) lines) :error :ok)
     :text (str/join "\n" (map second lines))}))

(defn analyze-cmd
  "Brings the clj-kondo analysis cache of the project up to date (normally started in the
   background at session start in a large project)."
  [_ opts]
  (let [root (project-root opts)
        marker (state/file root "analyzing.edn")
        pid (.pid (java.lang.ProcessHandle/current))]
    (state/write-edn! marker {:pid pid :started (project/started-at pid)})
    (try
      (let [n (project/analyze-modules! root)]
        {:status :ok :text (str "formwork: analysed " n " file" (when (not= 1 n) "s") " in " root)})
      (finally (fs/delete-if-exists marker)))))

(defn trust-cmd
  "Lets the project's .formwork.edn switch on what runs project code automatically (automatic
   verification, a formatter program), for the file as it is now; `--remove` withdraws that."
  [_ opts]
  (let [root (project-root opts)
        file (get-in (project/inventory root) [:formwork-config :file])]
    (cond
      (nil? file)
      {:status :ok :text (str "There is no .formwork.edn for " root ": nothing to trust.")}
      (:remove opts)
      (do (config/trust! file true)
          {:status :ok
           :text (if-let [t (config/trust-of file)]
                   (str "No longer trusted by `formwork trust`: " file "\n"
                        "It is still trusted, at any content, by " (config/describe-trust t) ".")
                   (str "No longer trusted: " file))})
      :else
      (do (config/trust! file)
          {:status :ok
           :text (str "Trusted: " file " as it is now (a change to it needs `formwork trust` again).
"
                      (when-let [t (config/trust-of file)]
                        (when (= :folder (:by t))
                          (str "It was already trusted, at any content, by " (config/describe-trust t) ".\n")))
                      "Its settings may now run the project's own commands automatically:
"
                      (str/join "\n" (for [k (sort config/needs-trust)
                                           :let [v (get-in (project/context root opts) [:config k])]
                                           :when (some? (:value v))]
                                       (str "  " (namespace k) "/" (name k) " = " (pr-str (:value v)) " (" (name (:source v)) ")"))))}))))

(defn repl-stop [_ opts]
  (let [root (project-root opts)]
    {:status :ok :text (if (project/stop-daemon! root) "REPL stopped." "No REPL was running.")}))

;; ------------------------------------------------------------------ main

;; ------------------------------------------------------------------ hook adapter

(defn- auto-format!
  "Formats what changed when :format/auto asks for it at `moment` (:edit, :batch, :finish).
   Returns a note or nil. Never fails the hook: an unavailable formatter is silent here
   (`formwork doctor` says why)."
  [root opts moment files]
  (let [setting (config/value (:config (project/context root opts)) :format/auto)]
    (when (and (not= :off setting)
               (or (= setting moment) (and (= :finish moment) (= :batch setting))))
      (try (let [r (format-cmd files opts)]
             (when (and (= :ok (:status r)) (str/includes? (str (:text r)) "formatted"))
               (str (:text r) "\n(Formatting changed only layout. Re-read these lines before an exact-text edit of them.)")))
           (catch Exception _ nil)))))

(defn- unreadable-changes
  "Changed Clojure files (since the session started) that do not read, as [rel message]."
  [root]
  (vec (for [{:keys [path]} (project/changes-since-baseline root)
             :let [f (fs/path root path)
                   err (when (fs/exists? f) (repair/check (slurp (str f)) path))]
             :when err]
         [path (repair/describe err)])))

(defn- strings
  "All strings inside a JSON value (a tool response may be text or a structure)."
  [x]
  (cond (string? x) [x]
        (map? x) (mapcat strings (vals x))
        (sequential? x) (mapcat strings x)
        :else nil))

(defn- session-notices
  "What the user should know about formwork in this project and has not been told yet: what
   keeps it from doing its work, and what waits for their consent. Each is told once per
   project (a request in .formwork.edn once per version of the file), so a choice to leave it
   that way is not asked about again."
  [root opts]
  (let [config (:config (project/context root opts))
        told-file (state/file root "told.edn")
        told (or (state/read-edn told-file) #{})
        notices (concat
                 (when (and (config/value config :lint/enabled) (nil? (kondo/locate)))
                   [[[:kondo-missing]
                     (str "formwork: clj-kondo was not found, so edits get delimiter repair but no diagnostics. "
                          "`formwork setup` fetches it (or install it: https://github.com/clj-kondo/clj-kondo/blob/master/doc/install.md).")]])
                 (when-let [{:keys [value file]} (get-in config [:verify/auto :untrusted])]
                   [[[:untrusted (str file) (files/sha1 (slurp (str file)))]
                     (str "formwork: " (rel root file) " asks to run the project's tests automatically ("
                          (pr-str {:verify {:auto value}}) "); that needs your consent: `formwork trust`. Until then it is ignored.")]])
                 (when-let [{:keys [value file]} (get-in config [:format/executable :untrusted])]
                   [[[:untrusted-format (str file) (files/sha1 (slurp (str file)))]
                     (str "formwork: " (rel root file) " names a formatter program (" (pr-str {:format {:executable value}})
                          "); that needs your consent: `formwork trust`. Until then it is ignored.")]])
                 (when-let [big (seq (project/oversized root))]
                   [[[:oversized (mapv first big)]
                     (let [one? (= 1 (count big))]
                       (str "formwork: " (count big) " Clojure file" (if one? " is " "s are ") (large-files-text big (project/max-bytes root))
                            ". An edit tool's change to " (if one? "it" "one") " is checked; a shell command's change is not noticed, "
                            "and formatting at the end of a turn and automatic tests leave " (if one? "it" "them") " out. "
                            (large-files-advice big)))]])
                 (let [inst (project/formatter-installation root config)]
                   (when (and (not= :off (config/value config :format/auto)) (#{:executable :library} (:kind inst))
                              (not (fmt/installed? inst)))
                     [[[:formatter-missing (:formatter inst)]
                       (str "formwork: automatic formatting is on, but "
                            (if (= :executable (:kind inst))
                              (:missing inst)
                              (str "the " (name (:formatter inst)) " library is not installed: `formwork setup` fetches it.")))]])))
        fresh (remove (comp told first) notices)]
    (when (seq fresh)
      (state/write-edn! told-file (into (set told) (map first fresh))))
    (map second fresh)))

(defn hook
  "Adapter for harnesses with Claude-Code-style command hooks (Claude Code, Qwen Code, Codex
   CLI): reads the hook event (JSON) from stdin and returns the map to print as JSON, or nil.

     SessionStart        remember the state of all Clojure files; tell the user (once) what
                         keeps formwork from working or waits for their consent
     PostToolUse,
     PostToolUseFailure  check what the tool changed (repair, new diagnostics); the note becomes
                         additional context next to the tool result. A shell command that
                         exits non-zero is a *failure* event in some harnesses, and it may
                         have changed files all the same
     PostToolBatch       run the tests if files changed (verification after the last tool call)
     UserPromptSubmit    the developer's message: attach what the developer pointed at or shared
                         through the project's tools (formwork.loop), and what the project's
                         loader reported since the agent's last hook
     Stop                the same, and keep the agent working when they fail, when a file it
                         changed does not read, or when the project's loader failed on its text
     SessionEnd          note in the live loop's session registry that the session ended

   `--harness NAME` (and FORMWORK_SESSION_LABEL, or `--label`) say how the session registry names
   the session to the project's tools.

   With a process of the project reporting (formwork-report), the edit hooks also wait briefly
   for the project's own load of what the agent changed, and say how it went (formwork.loop).

   Options: :verify — \"batch\" (default: on PostToolBatch and Stop), \"each\" (also after every
   tool call, for harnesses without PostToolBatch), \"off\". :batch-budget S — the harness waits
   at most S seconds for a hook that runs between tool calls (see `verify --budget`)."
  [event opts]
  (let [event-name (:hook_event_name event)
        cwd (or (:cwd event) ".")
        input (:tool_input event)
        ;; a tool of an MCP server is a command: what it changed is found like a shell
        ;; command's (a path among its arguments may be what it only read)
        file (when-not (str/starts-with? (str (:tool_name event)) "mcp__")
               (some #(when (string? %) %) [(:file_path input) (:path input) (:filePath input)]))
        command (when (string? (:command input)) (:command input))
        sid (or (some-> (:session_id event) str not-empty) (:session opts))
        opts (cond-> opts
               (not (:project opts)) (assoc :project (str (project/root cwd)))
               sid (assoc :session sid))
        root (project-root opts)
        loop? (delay (loop-on? opts))
        mode (delay (name (config/value (:config (project/context root opts)) :verify/auto)))
        budget (:batch-budget opts)
        verify! (fn [between-calls?]
                  (when-not (= "off" @mode)
                    (verify-cmd nil (cond-> (assoc opts :modules true) (and between-calls? budget) (assoc :budget budget)))))
        context (fn [& texts]
                  (when-let [texts (seq (filter seq texts))]
                    {:hookSpecificOutput {:hookEventName event-name
                                          :additionalContext (str/join "\n\n" texts)}}))]
    (cond
      ;; installed globally: stay out of projects that are not Clojure projects (a Clojure
      ;; file edited outside any project is still checked). A monorepo root without a project
      ;; file of its own is taken on at session start when it has projects below it.
      (not (or (project/session-root cwd)
               (and file (check/clojure-file? file))
               (and (= "SessionStart" event-name) (seq (project/modules-below cwd)))))
      nil
      ;; an edit tool changed one file, and it is not Clojure
      (and file (not (check/clojure-file? file)) (not command))
      nil
      :else
      (case event-name
        "SessionStart" (do (project/snapshot! root)
                           (when (loop-present?) ((loop-fn 'cleanup!) (loop-root opts)))
                           (register-session! (assoc opts ::session-start true))
                           (when-let [notices (seq (session-notices root opts))]
                             {:systemMessage (str/join "\n" notices)}))
        ("PostToolUse" "PostToolUseFailure")
        (let [edited? (and file (check/clojure-file? file) (fs/exists? (fs/path cwd file)))
              ;; the loop waits after formatting, for the text as formwork leaves it
              r (if edited?
                  (after-edit [(str (fs/path cwd file))]
                              (assoc opts :loop-defer true :tool-failed? (= "PostToolUseFailure" event-name)))
                  (after-command nil (assoc opts :loop-defer true)))
              note (if edited? (:text r) (cond-> (str (:text r)) (not command) (str/replace ran-before-fix "")))
              formatted (when file (auto-format! root opts :edit [(str (fs/path cwd file))]))
              loop-note (when @loop?
                          (loop-after! opts (for [{:keys [path revs]} (:loop-changes r)]
                                              {:path path :revs (conj revs {:hash ((loop-fn 'content-hash) path) :by :formwork})})))]
          (when command
            (remember-seen-run! root (str/join "\n" (concat (strings (:tool_response event)) (strings (:error event)))) command))
          (context note
            formatted
            loop-note
            (when (= "each" @mode) (:text (verify! true)))))
        "UserPromptSubmit" (do (register-session! opts)
                               (when @loop?
                                 (let [{c :context notice :notice} ((loop-fn 'prompt!) (loop-root opts) sid (project/boundary root))]
                                   (not-empty (cond-> (or (context c) {})
                                                notice (assoc :systemMessage notice))))))
        "SessionEnd" (do (when (and sid (loop-present?))
                           ((loop-fn 'register!) sid (loop-root opts) {:ended? true}))
                         nil)
        "PostToolBatch" (context (auto-format! root opts :batch nil)
                          (:text (verify! true)))
        ;; formatting belongs to every finish; keeping the agent working, only to the first
        ;; stop in a row (the harness says when it is already continuing because of a stop hook)
        "Stop" (do
                 (auto-format! root opts :finish nil)
                 (register-session! opts)
                 (when-not (:stop_hook_active event)
                   (let [r (or (verify! false)
                               ;; without automatic verification, still: does every changed file read?
                               (when-let [u (seq (unreadable-changes root))] {:status :skipped :unreadable u}))
                         ;; the project's loader failed on the agent's own text (formwork.loop)
                         l (when @loop? ((loop-fn 'stop!) (loop-root opts) sid (loop-settings (loop-root opts) opts)))
                         reasons (remove nil?
                                         [(when (= :failed (:status r)) (:text r))
                                          (when (seq (:unreadable r))
                                            (str (str/join "\n" (for [[rel message] (:unreadable r)]
                                                                  (str rel " does not read as Clojure — " message)))
                                                 "\nThe tests were not run."))
                                          (:block l)])]
                     (cond
                       (seq reasons) {:decision "block" :reason (str/join "\n\n" reasons)}
                       (:report l) {:systemMessage (str "formwork: " (:report l))}))))
        nil))))

(def commands
  {"after-edit" [after-edit #{}]
   "after-command" [after-command #{}]
   "snapshot" [snapshot #{"--deps"}]
   "check" [check-files #{}]
   "fix" [fix-files #{}]
   "outline" [outline #{}]
   "replace-form" [replace-form #{}]
   "insert-form" [insert-form #{}]
   "eval" [eval-code #{}]
   "attach" [attach-cmd #{"--off" "--status" "--admit" "--ack"}]
   "attached-eval" [attached-eval #{"--confirm-check"}]
   "test" [run-tests #{}]
   "verify" [verify-cmd #{"--force" "--seen"}]
   "repl-stop" [repl-stop #{}]
   "trust" [trust-cmd #{"--remove"}]
   "analyze" [analyze-cmd #{}]
   "guard" [guard-cmd #{}]
   "doctor" [doctor #{}]
   "setup" [setup #{}]
   "config" [config-cmd #{}]
   "format" [format-cmd #{"--all" "--project-command"}]})

(defn -main [& args]
  (let [[cmd & more] args]
    (when (= "mcp" cmd)
      (let [[_ opts] (parse-args more #{})
            status ((requiring-resolve 'formwork.mcp/serve) opts)]
        (shutdown-agents)
        (System/exit status)))
    (when (= "hook" cmd)
      ;; a hook must never break the agent's tool call: problems go to stderr with exit 1,
      ;; which these harnesses treat as a non-blocking error
      (let [[_ opts] (parse-args more #{})
            status (try (when-let [out (hook (json/parse-string (slurp *in*) true) opts)]
                          (println (json/generate-string out)))
                        0
                        (catch Exception e
                          (binding [*out* *err*] (println (str "formwork hook: " (ex-message e))))
                          1))]
        (shutdown-agents)
        (System/exit status)))
    (when (#{"version" "--version" "-V"} cmd)
      (println (str "formwork " version))
      (System/exit 0))
    (if-let [[f flags] (get commands cmd)]
      (let [[pos opts] (parse-args more (conj flags "--json"))
            status (try (emit opts (f pos opts))
                        (catch Exception e
                          (binding [*out* *err*] (println (str "formwork " cmd ": " (ex-message e))))
                          3))]
        (shutdown-agents)
        (System/exit status))
      (do (println usage)
          (System/exit (if (#{"help" "--help" "-h" nil} cmd) 0 2))))))
