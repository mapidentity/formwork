(ns formwork.runtime
  "Runtime backends: how formwork runs a project's own code — its tests (`formwork test`, the
   automatic verification) and its persistent REPL (`formwork eval`).

   formwork itself needs nothing but Babashka. A backend's requirements apply only to the
   projects that use it:

     :jvm   deps.edn projects      the Clojure CLI and a JDK (`clojure`, `java`)
     :lein  project.clj projects   Leiningen and a JDK
     :bb    bb.edn projects        Babashka — the one that runs formwork
     :none                         no runtime: repair, diagnostics and form tools only

   The backend follows from the project files: deps.edn means :jvm (it wins over a bb.edn,
   which JVM projects often carry for tasks: those tasks are still used as the project's
   commands), project.clj :lein, a bb.edn alone :bb, anything else :none. The :runtime
   setting (formwork.config) chooses one explicitly. Babashka never stands in for the JVM:
   a JVM project whose tools are missing is not run at all, and the commands that need them
   say so while everything else keeps working.

   Which command runs the tests comes from the project (formwork.discovery): its bb.edn
   task, Makefile target, deps.edn alias, `lein test` or package.json script, in that order,
   unless .formwork.edn names one. Only a Babashka project without any falls back to
   formwork's own runner."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ids #{:jvm :lein :bb :none})

;; ------------------------------------------------------------------ this process's runtime

(defn runtime-name
  "The Clojure runtime this formwork process is running on: :bb, :jolt or :jvm."
  []
  (cond
    (System/getProperty "babashka.version") :bb
    (System/getProperty "jolt.version") :jolt
    :else :jvm))

(defn bb? [] (= :bb (runtime-name)))

(defn jolt? [] (= :jolt (runtime-name)))

(defn- read-edn-file [f]
  (when (fs/exists? f)
    (try (edn/read-string {:default (fn [_ v] v)} (slurp (str f)))
         (catch Exception _ nil))))

(defn deps-edn [root] (read-edn-file (fs/path root "deps.edn")))
(defn bb-edn [root] (read-edn-file (fs/path root "bb.edn")))

(defn select
  "{:id :jvm|:lein|:bb|:none :why text} for the project at `root`. `choice` (the :runtime
   setting, see formwork.config) overrides the detection."
  [root & [choice]]
  (let [choice (some-> choice str/trim str/lower-case not-empty)]
    (cond
      (and choice (not= "auto" choice))
      (let [id (keyword choice)]
        (if (ids id)
          {:id id :why "chosen explicitly"}
          (throw (ex-info (str "Unknown runtime " (pr-str choice) ": use jvm, lein, bb, none or auto.") {}))))
      (fs/exists? (fs/path root "deps.edn"))
      {:id :jvm :why (str "deps.edn" (when (fs/exists? (fs/path root "bb.edn")) "; bb.edn tasks are used as commands"))}
      (and (fs/exists? (fs/path root "project.clj"))
           (re-find #"\(defproject\s" (slurp (str (fs/path root "project.clj")))))
      {:id :lein :why "project.clj"}
      (fs/exists? (fs/path root "bb.edn")) {:id :bb :why "bb.edn"}
      (fs/exists? (fs/path root "shadow-cljs.edn"))
      {:id :none :why "shadow-cljs.edn (ClojureScript has no runtime backend yet)"}
      :else {:id :none :why "no deps.edn or bb.edn"})))

;; ------------------------------------------------------------------ tools

(defn java-executable
  "The java the Clojure CLI would use: $JAVA_CMD, $JAVA_HOME/bin/java or java on the PATH."
  []
  (or (some-> (System/getenv "JAVA_CMD") not-empty)
      (some-> (System/getenv "JAVA_HOME") not-empty (fs/path "bin" "java") (#(when (fs/exists? %) (str %))))
      (some-> (fs/which "java") str)))

(defn bb-executable
  "The Babashka that runs formwork (so a project gets the same version), else bb on the PATH."
  []
  (or (some-> (System/getenv "FORMWORK_BB") not-empty)
      (let [self (try (-> (java.lang.ProcessHandle/current) .info .command (.orElse nil))
                      (catch Exception _ nil))]
        (when (and self (re-find #"(?:^|[/\\])bb(?:\.exe)?$" self)) self))
      (some-> (fs/which "bb") str)))

(defn missing
  "nil when the backend can run, else a sentence saying what is not installed."
  [{:keys [id]}]
  (case id
    :jvm (let [clj (fs/which "clojure") java (java-executable)]
           (when-not (and clj java)
             (str "This is a deps.edn project: running its code needs the Clojure CLI and a JDK, and "
                  (cond (and (not clj) (not java)) "neither `clojure` nor `java` was"
                        (not clj) "no `clojure` was"
                        :else "no `java` was")
                  " found. Repair, diagnostics and form tools work without them.")))
    :lein (let [lein (fs/which "lein") java (java-executable)]
            (when-not (and lein java)
              (str "This is a Leiningen project: running its code needs Leiningen and a JDK, and "
                   (cond (and (not lein) (not java)) "neither `lein` nor `java` was"
                         (not lein) "no `lein` was"
                         :else "no `java` was")
                   " found. Repair, diagnostics and form tools work without them.")))
    :bb (when-not (bb-executable) "No `bb` executable was found to run the project with.")
    :none "No runtime for this project: formwork can check, lint and edit it, but not run it."))

;; ------------------------------------------------------------------ the JVM backend

(defn- jvm-classpath [root]
  (let [deps (deps-edn root)]
    (if-not deps
      {:error "No deps.edn found."}
      (let [alias? (contains? (:aliases deps) :test)
            r @(apply p/process {:dir (str root) :out :string :err :string}
                      (cond-> ["clojure" "-Spath"] alias? (conj "-A:test")))]
        (if (zero? (:exit r))
          {:classpath (last (str/split-lines (str/trim (:out r))))}
          {:error (str "Could not compute the project classpath:\n" (str/trim (str (:out r) (:err r))))})))))

(defn- lein-classpath [root]
  (let [r @(p/process {:dir (str root) :out :string :err :string} "lein" "with-profile" "+test" "classpath")]
    (if (zero? (:exit r))
      {:classpath (last (str/split-lines (str/trim (:out r))))}
      {:error (str "Could not compute the project classpath:\n" (str/trim (str (:out r) (:err r))))})))

(defn- test-runner
  "Which clojure.test runner the :test alias starts, as far as formwork can select tests with it."
  [main-opts]
  (let [m (str/join " " (map str main-opts))]
    (cond (re-find #"cognitect\.test-runner" m) :cognitect
          (re-find #"kaocha\.runner" m) :kaocha)))

(defn- jvm-test-command
  "The :test alias, with formwork's report guard loaded first when the alias names a main
   namespace (see resources/formwork/test_guard.clj). `guard` is the path of test_guard.clj."
  [root target guard]
  (let [main-opts (get-in (deps-edn root) [:aliases :test :main-opts])
        runner (test-runner main-opts)
        selector (cond (= :all target) []
                       (= :kaocha runner) ["--focus" target]
                       (str/includes? target "/") ["-v" target]
                       :else ["-n" target])]
    (cond
      (and (not= :all target) (nil? runner))
      {:error (str "formwork cannot select single tests with the runner of the :test alias ("
                   (str/join " " main-opts) "); run them all, or use the runner's own options in a shell.")}
      (and (= "-m" (first main-opts)) (every? string? main-opts))
      {:command (into ["clojure" "-Sdeps" (pr-str {:aliases {:formwork/test {:main-opts (into ["-i" guard] main-opts)}}})
                       "-M:test:formwork/test"]
                      selector)}
      :else {:command (into ["clojure" "-M:test"] selector)})))

(def jvm-opts
  ["-XX:-OmitStackTraceInFastThrow" "-XX:+UseSerialGC" "-Xmx1g" "-Dclojure.main.report=stderr"])

;; ------------------------------------------------------------------ the Babashka backend

(defn- bb-test-task [root]
  (let [t (get-in (bb-edn root) [:tasks 'test])]
    (when (map? t) t)))

(defn bb-test-paths
  "Directories with test code: the :extra-paths of the project's `test` task, and test/."
  [root]
  (->> (concat (:extra-paths (bb-test-task root)) ["test"])
       (filter string?)
       (map #(str (fs/normalize (fs/path root %))))
       (filter fs/directory?)
       distinct
       vec))

(defn- bb-source-paths
  "With a bb.edn, Babashka puts its :paths on the classpath itself; without one, src/ and
   resources/ are used."
  [root]
  (if (fs/exists? (fs/path root "bb.edn"))
    []
    (->> ["src" "resources"] (map #(fs/path root %)) (filter fs/directory?) (map str) vec)))

(defn- bb-base-command [root]
  (cond-> [(bb-executable)]
    (fs/exists? (fs/path root "bb.edn")) (into ["--config" (str (fs/path root "bb.edn"))])))

(defn- bb-options
  "What the runner and the REPL server need to know beyond bb.edn: extra classpath entries
   and the extra dependencies of the `test` task."
  [root]
  {:root (str root)
   :paths (into (bb-source-paths root) (bb-test-paths root))
   :test-paths (bb-test-paths root)
   :extra-deps (or (:extra-deps (bb-test-task root)) {})})

(defn- bb-has-tests? [root]
  (some (fn [dir] (some #(re-find #"\.(clj|cljc|bb)$" (str %)) (fs/glob dir "**")))
        (bb-test-paths root)))

;; ------------------------------------------------------------------ dispatch

(defn classpath
  "The project's classpath, {:classpath s} or {:error message}."
  [root rt]
  (or (when-let [m (missing rt)] {:error m})
      (case (:id rt)
        :jvm (jvm-classpath root)
        :lein (lein-classpath root)
        :bb (let [r @(apply p/process {:dir (str root) :out :string :err :string}
                            (concat (bb-base-command root)
                                    ["-e" "(println (babashka.classpath/get-classpath))"]))]
              (if (zero? (:exit r))
                {:classpath (str/join (System/getProperty "path.separator")
                                      (remove str/blank? (concat [(str/trim (:out r))] (:paths (bb-options root)))))}
                {:error (str "Could not compute the project classpath:\n" (str/trim (str (:out r) (:err r))))})))))

(defn- normalize-target [target]
  (let [t (str/trim (str target))]
    (if (or (str/blank? t) (= "all" (str/lower-case t))) :all t)))

(defn- command-missing
  "nil when the program of `command` can be started in `root`, else a sentence."
  [root command]
  (let [prog (first command)]
    (when-not (or (fs/which prog) (fs/executable? (if (fs/absolute? prog) prog (fs/path root prog))))
      (str "The project's test command `" (str/join " " command) "` needs `" prog "`, which was not found."))))

(defn test-command
  "How to run the project's tests: {:command [...] :source s} or {:error message} (with
   :no-tests true when the project has none). `target` is all, a namespace or ns/var;
   `configured` is the effective :test/command setting {:value [...] :source s} or nil;
   `files` maps resource names to the paths of the project-side files."
  [root rt target files & [configured]]
  (let [target (normalize-target target)
        cmd (:value configured)
        source (some-> (:source configured) name)
        bb-runner (fn [t]
                    (if (bb-has-tests? root)
                      {:command (into (bb-base-command root)
                                      [(get files "formwork/bb_test_runner.clj")
                                       (pr-str (assoc (bb-options root) :target (if (= :all t) "all" t)))])
                       :source "formwork's Babashka test runner"}
                      {:error "No test command is declared and there is no test directory with Clojure files."
                       :no-tests true}))]
    (cond
      ;; a part of the suite: only where formwork knows how to select it
      (not= :all target)
      (or (when-let [m (when-not (= :none (:id rt)) (missing rt))] {:error m})
          (case (:id rt)
            :bb (bb-runner target)
            :jvm (if (contains? (:aliases (deps-edn root)) :test)
                   (jvm-test-command root target (get files "formwork/test_guard.clj"))
                   {:error "No :test alias in deps.edn: formwork cannot select single tests."})
            :lein {:command (if (str/includes? target "/") ["lein" "test" ":only" target] ["lein" "test" target])}
            {:error "formwork cannot select single tests in this project; run the whole suite."}))

      ;; the whole suite: the project's own command
      (= ["clojure" "-M:test"] cmd)
      (or (when-let [m (missing {:id :jvm})] {:error m})
          (assoc (jvm-test-command root :all (get files "formwork/test_guard.clj")) :source source))

      (and (= "bb" (first cmd)) (bb-executable))
      ;; a bb task runs in this process: the guard is loaded before it (print limits, deadline)
      {:command (into [(bb-executable) "--init" (get files "formwork/bb_test_guard.clj")] (rest cmd))
       :source source}

      (seq cmd)
      (or (when-let [m (or (when (#{"clojure" "clj" "lein"} (first cmd)) (missing {:id (if (= "lein" (first cmd)) :lein :jvm)}))
                           (command-missing root cmd))]
            {:error m})
          {:command cmd :source source})

      (= :bb (:id rt)) (bb-runner :all)
      (= :none (:id rt)) {:error (missing rt) :no-tests true}
      :else (or (when-let [m (missing rt)] {:error m})
                {:error (case (:id rt)
                          :jvm "No test command found: no :test alias in deps.edn, no bb.edn task or Makefile target `test`."
                          "No test command found.")
                 :no-tests true}))))

(defn repl-command
  "The command that starts the project's REPL daemon (the protocol is the same for every
   backend: see resources/formwork/repl_server.clj), or {:error message}. `server-args` are
   the server's own arguments."
  [root rt files server-args]
  (or (when-let [m (missing rt)] {:error m})
      (case (:id rt)
        (:jvm :lein) (let [cp (if (= :lein (:id rt)) (lein-classpath root) (jvm-classpath root))]
                       (if (:error cp)
                         cp
                         {:command (concat [(or (java-executable) "java")] jvm-opts
                                           ["-cp" (:classpath cp) "clojure.main" (get files "formwork/repl_server.clj")]
                                           server-args)}))
        :bb {:command (concat (bb-base-command root)
                              [(get files "formwork/bb_repl_server.clj")]
                              server-args
                              [(pr-str (bb-options root))])})))

(def labels {:jvm "JVM Clojure" :lein "JVM Clojure (Leiningen)" :bb "Babashka" :none "none"})

(defn tools-line
  "The tools the backend needs and where they were found."
  [root rt]
  (case (:id rt)
    (:jvm :lein) (str (if (= :lein (:id rt)) "lein: " "clojure: ")
                      (or (some-> (fs/which (if (= :lein (:id rt)) "lein" "clojure")) str) "not found")
                      "; java: " (or (java-executable) "not found"))
    :bb (str "bb: " (bb-executable)
             "; test paths: " (let [ps (bb-test-paths root)]
                                (if (seq ps) (str/join ", " (map #(str (fs/relativize root %)) ps)) "none")))
    nil))
