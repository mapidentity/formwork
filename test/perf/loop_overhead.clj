;; The live loop's overhead, without any model: the hooks as the separate processes Claude Code
;; starts, with and without processes that report to formwork, and formwork-report's cost per
;; load in the project's process.
;;
;;   bb test/perf/loop_overhead.clj [RESULT.md]      (from the repository root; a few minutes)
;;
;; Hooks: the median of 9 warm runs (after 2 discarded) on a small Babashka project. The JVM rows
;; of the library need the Clojure CLI on the PATH.
(ns loop-overhead
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(when (some-> (first *command-line-args*) (str/starts-with? "-"))
  (println "Usage: bb test/perf/loop_overhead.clj [RESULT.md]   (from the repository root)")
  (System/exit 0))

(def launcher (str (fs/absolutize "bin/formwork")))
;; FORMWORK_BASELINE=<a checkout without the loop>: one more row, that checkout's launcher
(def baseline (some-> (System/getenv "FORMWORK_BASELINE") not-empty (fs/path "bin" "formwork") fs/absolutize str))
(def report-src (str (fs/absolutize "report/src")))
(def watcher (str (fs/absolutize "test/loop/watcher.clj")))
(def work (str (fs/create-temp-dir {:prefix "formwork-loop-perf-"})))
(def state (str (fs/path work "state")))
(def env {"FORMWORK_STATE_DIR" state})

(defn- project! [name]
  (let [dir (fs/path work name)]
    (fs/create-dirs (fs/path dir "src" "demo"))
    (spit (str (fs/path dir "bb.edn")) "{:paths [\"src\"]}\n")
    (spit (str (fs/path dir "src" "demo" "core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b))\n")
    (str dir)))

(defn- ms [f] (let [t0 (System/nanoTime)] (f) (/ (- (System/nanoTime) t0) 1e6)))
(defn- median [xs] (nth (sort xs) (quot (count xs) 2)))

(defn- hook! [dir event & [extra]]
  @(p/process {:dir dir :in (json/generate-string (merge {:cwd dir :session_id "perf"} event))
               :out :string :err :string :extra-env (merge env (dissoc extra ::launcher))}
              (get extra ::launcher launcher) "hook"))

(defn- timed [n f] (dotimes [_ 2] (f)) (median (repeatedly n #(ms f))))

(def bodies (atom 0))
(defn- edit-event [dir]
  (let [f (str (fs/path dir "src" "demo" "core.clj"))]
    (spit f (str "(ns demo.core)\n\n(defn add [a b]\n  (+ a b " (swap! bodies inc) "))\n"))
    {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path f}}))

(defn- row [label & cells] (str "| " label " | " (str/join " | " cells) " |"))
(defn- f0 [x] (format "%.0f" (double x)))

(defn- hook-rows [dir label & [extra]]
  [(row label
        (f0 (timed 9 #(hook! dir (edit-event dir) extra)))
        (f0 (timed 9 #(hook! dir {:hook_event_name "UserPromptSubmit" :prompt "hi"} extra)))
        (f0 (timed 9 #(hook! dir {:hook_event_name "Stop"} extra))))])

(defn- bb-eval [dir code]
  @(p/process {:dir dir :out :string :err :string :extra-env env} "bb" "-cp" report-src "-e" code))

(defn- start-watcher! [dir]
  (let [proc (p/process {:dir dir :out :discard :err :discard :extra-env env} "bb" "-cp" (str "src:" report-src) watcher)]
    (loop [i 0]
      (when (and (< i 200) (not (some #(str/includes? (slurp (str %)) ":watching")
                                       (fs/glob (fs/path state "loop") "*.runtime.edn"))))
        (Thread/sleep 50) (recur (inc i))))
    proc))

(def out (atom []))
(defn- say [& lines] (doseq [l lines] (println l) (swap! out conj l)))

(let [dir (project! "app")
      other (project! "other")]
  (say "# The live loop's overhead" ""
       (str "Babashka " (str/trim (:out @(p/process {:out :string} "bb" "--version")))
            ", " (System/getProperty "os.name") " " (System/getProperty "os.arch")
            ", " (.availableProcessors (Runtime/getRuntime)) " processors; medians of 9 warm runs, ms.")
       ""
       "## Hooks (each a new process)" ""
       (row "Situation" "PostToolUse (an edit)" "UserPromptSubmit" "Stop")
       (row "---" "---:" "---:" "---:"))
  (hook! dir {:hook_event_name "SessionStart"})
  (when baseline
    (apply say (hook-rows dir "without the loop (the baseline checkout)" {::launcher baseline})))
  (apply say (hook-rows dir "no process reports (no loop directory)"))
  (apply say (hook-rows dir "loop switched off (`FORMWORK_LOOP=off`)" {"FORMWORK_LOOP" "off"}))
  ;; 50 ended processes of another project, and one of this project that only pointed
  (dotimes [_ 50] (bb-eval other "(require '[formwork.report :as r]) (r/pointed! {:var \"x/y\"})"))
  (apply say (hook-rows dir "50 ended processes of another project"))
  (bb-eval dir "(require '[formwork.report :as r]) (dotimes [_ 70] (r/show! (apply str (repeat 3500 \"v\"))))")
  (apply say (hook-rows dir "+ an ended process of this project, 2 full segments (512 KB)"))
  (let [w (start-watcher! dir)]
    (try
      (apply say (hook-rows dir "+ a running watcher of this project (100 ms poll; the edit row waits for its report)"))
      (finally (p/destroy-tree w))))
  (let [w (start-watcher! dir)]
    (try
      (say "" (str "Delivering one pointer (UserPromptSubmit with a pointer waiting): "
                   (f0 (median (for [_ (range 9)]
                                 (do (bb-eval dir "(require '[formwork.report :as r]) (r/pointed! {:file {:path \"src/demo/core.clj\" :line 4}})")
                                     (ms #(hook! dir {:hook_event_name "UserPromptSubmit" :prompt "hi"})))))) " ms"))
      (finally (p/destroy-tree w)))))

;; ------------------------------------------------------------------ the library, in-process

(def lib-code
  "(require '[formwork.report :as r])
   (let [dir (java.io.File. (System/getProperty \"java.io.tmpdir\"))
         mk (fn [kb] (let [f (java.io.File/createTempFile \"perf\" \".clj\")]
                       (spit f (str \"(ns perf.x)\\n\" (apply str (repeat (* kb 16) \"(def a 1234567890123456789012345678901234567890123456789012345678)\\n\"))))
                       (.deleteOnExit f) (str f)))
         med (fn [xs] (nth (sort xs) (quot (count xs) 2)))
         us (fn [f n] (dotimes [_ 50] (f)) (med (repeatedly n #(let [t0 (System/nanoTime)] (f) (/ (- (System/nanoTime) t0) 1e3)))))]
     (doseq [kb [4 40 400]]
       (let [f (mk kb)]
         (println (format \"| %d KB file | %.0f | %.0f | %.0f |\" kb
                          (us #(r/load! f (constantly nil)) 201)
                          (us #(load-file f) 21)
                          (us #(r/load! f (fn [] (load-file f))) 21)))))
     (println (format \"| `pointed!` | %.0f | | |\" (us #(r/pointed! {:var \"a/b\"}) 201)))
     (println (format \"| `show!` of a 1,000-entry map | %.0f | | |\" (us #(r/show! (zipmap (range 1000) (range))) 201))))")

(say "" "## formwork-report in the project's process (µs per call, median)" ""
     (row "" "`load!` reporting only (`(constantly nil)`)" "`load-file` alone" "`load!` around `load-file`")
     (row "---" "---:" "---:" "---:")
     "**Babashka**")
(apply say (str/split-lines (str/trim (:out @(p/process {:out :string :err :string :extra-env env} "bb" "-cp" report-src "-e" lib-code)))))
(if (fs/which "clojure")
  (do (say "**JVM** (Clojure CLI)")
      (apply say (str/split-lines (str/trim (:out @(p/process {:out :string :err :string :extra-env env :dir "report"}
                                                               "clojure" "-M" "-e" lib-code))))))
  (say "**JVM**: skipped (no Clojure CLI)"))

(when-let [f (first *command-line-args*)] (spit f (str (str/join "\n" @out) "\n")))
(fs/delete-tree work)
