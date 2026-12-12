;; formwork's own overhead, without any model: every operation as the separate process a hook
;; or an extension starts, on generated projects of three sizes.
;;
;;   bb test/perf/overhead.clj [RESULT.md]      (from the repository root; takes a few minutes)
;;
;; The projects are generated from formwork's own sources (namespaces renamed per copy, so the
;; files require each other as real code does): small 5 files, medium 150, large 2,500 plus a
;; node_modules tree of 20,000 files and a .git directory of 5,000 objects. clj-kondo must be
;; installed (`formwork setup`); cljfmt for the formatting row. Cold = empty formwork state;
;; warm = the median of 5 runs after it.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core]
         '[clojure.string :as str])

(def launcher (str (fs/absolutize "bin/formwork")))
(def sources (->> (fs/glob "src/formwork" "*.clj") (map str) sort vec))
(def work (str (fs/create-temp-dir {:prefix "formwork-perf-"})))
(def state (str (fs/path work "state")))

(defn- env [] {"FORMWORK_STATE_DIR" state})

(defn- run [dir args & [stdin]]
  (let [t0 (System/nanoTime)
        r @(apply p/process {:dir dir :in (or stdin "") :out :string :err :string
                             :extra-env (env)}
                  launcher args)]
    (when-not (#{0 1} (:exit r))
      (binding [*out* *err*] (println "failed:" args (:err r))))
    (/ (- (System/nanoTime) t0) 1e6)))

(defn- median [xs] (nth (sort xs) (quot (count xs) 2)))

(defn- module! [dir i]
  (doseq [f sources]
    (let [base (fs/strip-ext (fs/file-name f))
          text (-> (slurp f)
                   (str/replace #"\bformwork\.([a-z-]+)" (str "gen.m" i ".$1")))
          target (fs/path dir "src" "gen" (str "m" i) (str base ".clj"))]
      (fs/create-dirs (fs/parent target))
      (spit (str target) text))))

(defn- project! [name n-files & [{:keys [noise?]}]]
  (let [dir (str (fs/path work name))
        per (count sources)]
    (fs/create-dirs dir)
    (spit (str (fs/path dir "deps.edn")) "{:paths [\"src\"]}\n")
    (spit (str (fs/path dir ".formwork.edn")) "{:test {:command [\"true\"]}}\n")
    (if (< n-files per)
      (do (module! dir 0)
          (doseq [f (drop n-files (sort (map str (fs/glob (fs/path dir "src") "**.clj"))))] (fs/delete f)))
      (dotimes [i (quot n-files per)] (module! dir i)))
    (when noise?
      (dotimes [d 2000]
        (let [nd (fs/path dir "node_modules" (str "pkg" d) "lib")]
          (fs/create-dirs nd)
          (dotimes [f 10] (spit (str (fs/path nd (str "f" f ".js"))) "module.exports = 1;\n"))))
      (dotimes [d 50]
        (let [gd (fs/path dir ".git" "objects" (format "%02x" d))]
          (fs/create-dirs gd)
          (dotimes [f 100] (spit (str (fs/path gd (str "o" f))) "x"))))
      (spit (str (fs/path dir ".git" "HEAD")) "ref: refs/heads/main\n"))
    {:dir dir :files (count (fs/glob (fs/path dir "src") "**.clj"))}))

(defn- event [dir m] (cheshire.core/generate-string (merge {:cwd dir :session_id "perf"} m)))

(defn- measure [{:keys [dir]}]
  (let [target (str (first (sort (map str (fs/glob (fs/path dir "src") "**/check.clj")))))
        rel (str (fs/relativize dir target))
        original (slurp target)
        bash-ev (event dir {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "ls"}})
        edit-ev (event dir {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path rel}})
        start-ev (event dir {:hook_event_name "SessionStart"})
        warm (fn [f] (median (vec (repeatedly 5 f))))
        restore! #(spit target original)
        edit! #(spit target (str original "\n(defn added [x]\n  (inc x))\n"))
        break! #(spit target (str original "\n(defn added [x]\n  (let [y (inc x)]\n    (* y 2))\n"))]
    (fs/delete-tree state)
    (array-map
     "configuration (`config --json`)" [(run dir ["config" "--json"]) (warm #(run dir ["config" "--json"]))]
     "session start (snapshot, analysis cache)" [(run dir ["hook"] start-ev) (warm #(run dir ["hook"] start-ev))]
     "shell command, nothing changed (hook)" [nil (warm #(run dir ["hook"] bash-ev))]
     "shell command, one file changed (hook)" [nil (warm #(do (edit!) (let [t (run dir ["hook"] bash-ev)] (restore!) (run dir ["after-command"]) t)))]
     "edit, valid code (hook)" [nil (warm #(do (edit!) (let [t (run dir ["hook"] edit-ev)] (restore!) t)))]
     "edit, missing closer repaired (hook)" [nil (warm #(do (break!) (let [t (run dir ["hook"] edit-ev)] (restore!) t)))]
     "format one changed form" [nil (warm #(do (edit!) (let [t (run dir ["format" rel])] (restore!) t)))]
     "verify (test command `true`)" [nil (warm #(do (edit!) (let [t (run dir ["verify"])] (restore!) t)))]
     "doctor" [nil (warm #(run dir ["doctor"]))])))

(defn- fmt [ms] (if ms (format "%.0f" ms) "–"))

(let [out (first *command-line-args*)
      outside (str (fs/create-dirs (fs/path work "not-clojure")))
      bash-out (event outside {:hook_event_name "PostToolUse" :tool_name "Bash" :tool_input {:command "ls"}})
      baseline (median (vec (repeatedly 5 #(let [t0 (System/nanoTime)] @(p/process {:out :string} "bb" "-e" "nil") (/ (- (System/nanoTime) t0) 1e6)))))
      projects [["small" (project! "small" 5)]
                ["medium" (project! "medium" 150)]
                ["large" (project! "large" 2500 {:noise? true})]]
      results (for [[label p] projects] [label (:files p) (measure p)])
      rows (keys (nth (first results) 2))
      table (str "| milliseconds (cold / warm median of 5) | "
                 (str/join " | " (for [[label n] results] (str label " (" n " files)"))) " |\n"
                 "|---|" (str/join "|" (repeat (count results) "---:")) "|\n"
                 (str/join "\n" (for [r rows]
                                  (str "| " r " | "
                                       (str/join " | " (for [[_ _ m] results
                                                             :let [[c w] (get m r)]]
                                                         (if c (str (fmt c) " / " (fmt w)) (fmt w))))
                                       " |"))))
      text (str "Babashka start alone (`bb -e nil`): " (fmt baseline) " ms\n"
                "Outside a Clojure project, a hook for a shell command: "
                (fmt (median (vec (repeatedly 5 #(run outside ["hook"] bash-out))))) " ms\n\n"
                table "\n")]
  (println text)
  (when out (spit out text))
  ;; the large project's first analysis runs in the background: let it finish before cleaning up
  (loop [i 0]
    (when (and (< i 1500) (seq (fs/glob state "*/analyzing.edn")))
      (Thread/sleep 200)
      (recur (inc i))))
  (fs/delete-tree work))
