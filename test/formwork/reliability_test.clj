(ns formwork.reliability-test
  "End-to-end tests of how formwork behaves when things go wrong or happen at once: parallel
   checks, broken or unwritable state, files that change under it, links that lead out of the
   project, commands that hang or flood their output, malformed sources. The rule they check:
   a formwork failure never breaks the agent's tool call and never leaves a project file in a
   state nobody was told about."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [formwork.files]
            [formwork.support :refer [*dirs* bb-project env fw hook launcher project! settings with-temp-root]]))

(use-fixtures :each with-temp-root)

(def ^:private root-user? (= "root" (System/getProperty "user.name")))

(defn- state-root [] (str (fs/path (:root *dirs*) "cache" "formwork")))

(defn- edit-event [dir rel] {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path rel} :cwd dir})

(defn- no-exception? [{:keys [out]}]
  (not (re-find #"formwork [a-z-]+: |Exception|Stack trace" out)))

;; ------------------------------------------------------------------ concurrency

(deftest parallel-checks-lose-nothing
  (let [files (into {"bb.edn" "{:paths [\"src\"]}\n"}
                    (for [i (range 12)] [(str "src/demo/m" i ".clj") (str "(ns demo.m" i ")\n\n(defn f [x]\n  x)\n")]))
        dir (project! "parallel" files)]
    (hook dir {:hook_event_name "SessionStart"})
    (doseq [i (range 12)]
      (spit (str (fs/path dir (str "src/demo/m" i ".clj"))) (str "(ns demo.m" i ")\n\n(defn f [x]\n  (inc nope))\n")))
    (testing "twelve checks at the same time (parallel tool calls) each report their own file"
      (let [runs (doall (for [i (range 12)]
                          (p/process {:dir dir :out :string :err :out :env (env)}
                                     launcher "after-edit" (str "src/demo/m" i ".clj"))))
            outs (map (comp :out deref) runs)]
        (is (every? #(str/includes? % "Unresolved symbol: nope") outs))))
    (testing "and none of their updates is lost: nothing is reported a second time"
      (is (= "" (:out (fw dir ["after-command"])))))))

;; ------------------------------------------------------------------ state

(deftest corrupted-state-is-ignored
  (let [dir (project! "corrupt" bb-project)]
    (hook dir {:hook_event_name "SessionStart"})
    (doseq [f (fs/glob (state-root) "**")
            :when (fs/regular-file? f)]
      (spit (str f) "{:truncated ["))
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")
    (let [r (hook dir (edit-event dir "src/demo/core.clj"))]
      (is (no-exception? r))
      (is (str/includes? (get-in r [:json :hookSpecificOutput :additionalContext]) "line 4: added `)`")
          "the repair still happens and is reported"))
    (is (no-exception? (fw dir ["after-command"])))
    (is (no-exception? (fw dir ["doctor"])))))

(deftest state-that-cannot-be-written
  (let [dir (project! "nostate" bb-project)
        blocker (str (fs/path (:root *dirs*) "a-file"))
        opts {:extra {"FORMWORK_STATE_DIR" (str blocker "/state")}}]
    (spit blocker "not a directory")
    (is (= 0 (:exit (hook dir {:hook_event_name "SessionStart"} opts))) "session start goes on")
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")
    (let [r (hook dir (edit-event dir "src/demo/core.clj") opts)]
      (is (= 0 (:exit r)))
      (is (str/includes? (get-in r [:json :hookSpecificOutput :additionalContext]) "added `)`")))
    (is (str/includes? (:out (fw dir ["doctor"] opts)) "Status: ready"))))

(deftest interrupted-runs-leave-nothing-that-matters
  (let [dir (project! "interrupted" bb-project)]
    (hook dir {:hook_event_name "SessionStart"})
    (let [sdir (first (fs/list-dir (state-root)))]
      ;; a write that was cut off, and a background analysis that died
      (spit (str (fs/path sdir ".files.edn.123.tmp")) "{:half")
      (spit (str (fs/path sdir "analyzing.edn")) "{:pid 999999 :started \"2020-01-01T00:00:00Z\"}"))
    (is (= 0 (:exit (hook dir {:hook_event_name "SessionStart"}))))
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b c))\n")
    (is (str/includes? (:out (fw dir ["after-command"])) "Unresolved symbol: c"))))

;; ------------------------------------------------------------------ files

(deftest files-changed-elsewhere-are-not-overwritten
  (testing "the repair is written only when the file still holds the text that was checked"
    (let [dir (project! "race" bb-project)
          f (str (fs/path dir "src/demo/core.clj"))]
      (spit f "(defn add [a b]\n  (+ a b)\n")
      (is (= :changed (formwork.files/write-source! f "something else" "(defn add [a b]\n  (+ a b))\n")))
      (is (= "(defn add [a b]\n  (+ a b)\n" (slurp f))))))

(deftest links-out-of-the-project
  (let [outside (project! "outside" {"lib/x.clj" "(ns x)\n\n(defn f [a]\n  a)\n"})
        dir (project! "linked" bb-project)
        target (str (fs/path outside "lib/x.clj"))]
    (fs/create-sym-link (fs/path dir "src/demo/linked.clj") target)
    (fs/create-sym-link (fs/path dir "src/ext") (fs/path outside "lib"))
    (hook dir {:hook_event_name "SessionStart"})
    (spit target "(ns x)\n\n(defn f [a]\n  (inc a)\n")
    (testing "a shell command's check does not follow links out of the project"
      (is (= "" (:out (fw dir ["after-command"]))))
      (is (= "(ns x)\n\n(defn f [a]\n  (inc a)\n" (slurp target)) "the file outside is not touched"))
    (testing "a file the agent edited through a link is repaired where it is; the link stays"
      (let [{:keys [out]} (fw dir ["after-edit" "src/demo/linked.clj"])]
        (is (str/includes? out "added `)`"))
        (is (= "(ns x)\n\n(defn f [a]\n  (inc a))\n" (slurp target)))
        (is (fs/sym-link? (fs/path dir "src/demo/linked.clj")))))))

(deftest nested-repositories-are-other-projects
  (let [dir (project! "outer" (assoc bb-project
                                     ".git/HEAD" "ref: refs/heads/main\n"
                                     "vendor/lib/.git/HEAD" "ref: refs/heads/main\n"
                                     "vendor/lib/src/lib/core.clj" "(ns lib.core)\n(defn g [] 1)\n"))]
    (hook dir {:hook_event_name "SessionStart"})
    (spit (str (fs/path dir "vendor/lib/src/lib/core.clj")) "(ns lib.core)\n(defn g []\n  (inc 1)\n")
    (is (= "" (:out (fw dir ["after-command"]))))
    (is (= "(ns lib.core)\n(defn g []\n  (inc 1)\n" (slurp (str (fs/path dir "vendor/lib/src/lib/core.clj")))))))

(deftest repairs-keep-the-file-what-it-is
  (let [dir (project! "perms" (assoc bb-project "script.bb" "#!/usr/bin/env bb\n(println :ok)\n"))
        f (fs/path dir "script.bb")]
    (when-not (fs/windows?)
      (fs/set-posix-file-permissions f "rwxr-x---")
      (hook dir {:hook_event_name "SessionStart"})
      (spit (str f) "#!/usr/bin/env bb\n(defn main []\n  (println :ok)\n")
      (is (str/includes? (:out (fw dir ["after-edit" "script.bb"])) "added `)`"))
      (is (= "rwxr-x---" (fs/posix->str (fs/posix-file-permissions f))))
      (is (fs/regular-file? f)))))

(deftest unwritable-file
  (let [dir (project! "readonly" bb-project)
        f (fs/path dir "src/demo/core.clj")]
    (when-not (or root-user? (fs/windows?))
      (spit (str f) "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")
      (fs/set-posix-file-permissions f "r--r--r--")
      (fs/set-posix-file-permissions (fs/parent f) "r-xr-xr-x")
      (try
        (let [{:keys [out] :as r} (fw dir ["after-edit" "src/demo/core.clj"])]
          (is (no-exception? r))
          (is (str/includes? out "could not write the repair")))
        (finally
          (fs/set-posix-file-permissions (fs/parent f) "rwxr-xr-x")
          (fs/set-posix-file-permissions f "rw-r--r--"))))))

(deftest malformed-sources
  (let [dir (project! "malformed" (assoc bb-project
                                         "src/demo/binary.clj" (apply str (map char [0 1 2 255 254 40 40 34]))
                                         "src/demo/empty.clj" ""
                                         "src/demo/bom.clj" "﻿(ns demo.bom)\n(defn f [] 1)\n"
                                         "src/demo/crlf.clj" "(ns demo.crlf)\r\n\r\n(defn f [x]\r\n  (inc x)\r\n"))]
    (doseq [rel ["src/demo/binary.clj" "src/demo/empty.clj" "src/demo/bom.clj" "src/demo/crlf.clj"]]
      (let [r (fw dir ["after-edit" rel])]
        (is (#{0 1} (:exit r)) rel)
        (is (no-exception? r) rel)))
    (testing "line endings survive a repair"
      (is (= "(ns demo.crlf)\r\n\r\n(defn f [x]\r\n  (inc x))\r\n" (slurp (str (fs/path dir "src/demo/crlf.clj"))))))))

;; ------------------------------------------------------------------ commands the project runs

(defn- processes [pred]
  (filter #(pred (str (.orElse (.commandLine (.info ^java.lang.ProcessHandle %)) "")))
          (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))))

(defn- left
  "What still runs of a test command `sh -c script` that starts `sleep n`s: the sleeps themselves
   and the shell, as \"pid command line\". Only these: a process that merely mentions the
   numbers (a terminal running these tests, say) is not one of them. With `script` nil, the
   sleeps only."
  [script & ns]
  (map #(str (.pid ^java.lang.ProcessHandle %) " " (.orElse (.commandLine (.info ^java.lang.ProcessHandle %)) ""))
       (processes (fn [cl] (or (and script (str/ends-with? cl (str "-c " script)))
                               (some #(re-find (re-pattern (str "(^|/)sleep " % "$")) cl) ns))))))

(defn- stop!
  "SIGTERM to a process started with babashka.process, as a harness that gives up on a hook
   sends it. Through its ProcessHandle: Process.destroy also closes the output being read."
  [proc]
  (.destroy (.toHandle ^java.lang.Process (:proc proc))))

(deftest test-runs-leave-no-processes
  (testing "a test command that runs past the hook's budget is stopped with everything it started"
    (let [script "sleep 3011 & sleep 3012"
          dir (project! "slow" (assoc bb-project ".formwork.edn" (pr-str {:test {:command ["sh" "-c" script]}})))]
      (hook dir {:hook_event_name "SessionStart"})
      (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n(defn add [a b] (+ b a))\n")
      (let [r (fw dir ["verify" "--budget" "2"])]
        (is (str/includes? (:out r) "take longer than 2 s")))
      (Thread/sleep 500)
      (is (empty? (left script 3011 3012)))))
  (testing "and when formwork itself is stopped (a harness that gives up on a hook)"
    (let [script "sleep 3013 & sleep 3014"
          dir (project! "stopped" (assoc bb-project ".formwork.edn" (pr-str {:test {:command ["sh" "-c" script]}})))
          proc (p/process {:dir dir :out :string :err :out :env (env)} launcher "verify" "--force")]
      ;; wait for the sleeps themselves: the shell, whose command line names them both, runs
      ;; before it has started either
      (loop [n 0] (when (and (< n 100) (< (count (left nil 3013 3014)) 2)) (Thread/sleep 100) (recur (inc n))))
      (is (= 2 (count (left nil 3013 3014))) "both sleeps run")
      (stop! proc)
      @proc
      (Thread/sleep 500)
      (is (empty? (left script 3013 3014))))))

(deftest a-process-started-while-formwork-stops-is-stopped-too
  ;; Listing the descendants and then stopping them (babashka.process's destroy-tree, used up to
  ;; 0.4.0) let a child forked in between outlive its stopped parent, reparented to pid 1 and no
  ;; longer listed. With this command, 7 of 8 such stops left 2–6 sleeps on Linux; two stops
  ;; per run make a miss unlikely. A stop between the two forks of the test above is the same race.
  (let [script (str "i=0; while [ $i -lt 5000 ]; do sleep 3015 & i=$((i+1)); "
                    "[ $i -eq 20 ] && : > forking; j=0; while [ $j -lt 200 ]; do j=$((j+1)); done; done; wait")]
    (try
      (doseq [run ["forking-1" "forking-2"]]
        (let [dir (project! run (assoc bb-project ".formwork.edn" (pr-str {:test {:command ["sh" "-c" script]}})))
              proc (p/process {:dir dir :out :string :err :out :env (env)} launcher "verify" "--force")]
          (loop [n 0] (when (and (< n 400) (not (fs/exists? (fs/path dir "forking")))) (Thread/sleep 10) (recur (inc n))))
          (is (fs/exists? (fs/path dir "forking")) "the command is starting processes")
          (stop! proc)   ; while it forks
          @proc
          (Thread/sleep 500)
          (let [l (left script 3015)]
            (is (empty? l) (str run ": nothing it started is left; left: " (vec (take 3 l)) " of " (count l))))))
      (finally
        (run! #(.destroyForcibly ^java.lang.ProcessHandle %)
              (processes (fn [cl] (or (str/ends-with? cl (str "-c " script)) (re-find #"(^|/)sleep 3015$" cl)))))))))

(defn- frozen
  "Those of `handles` stopped by a signal (state T), as \"pid command line\"."
  [handles]
  (keep (fn [^java.lang.ProcessHandle h]
          (let [st (str/trim (:out (p/shell {:out :string :err :string :continue true}
                                            (if (fs/exists? "/bin/ps") "/bin/ps" "ps") "-o" "stat=" "-p" (str (.pid h)))))]
            (when (str/starts-with? st "T")
              (str (.pid h) " " (.orElse (.commandLine (.info h)) "")))))
        handles))

(deftest formwork-killed-while-stopping-leaves-nothing-frozen
  ;; formwork freezes a command's processes before ending them. Killed in between (a harness
  ;; that follows SIGTERM with SIGKILL), it must not leave them stopped for good: a shell that
  ;; handles SIGTERM, like a JVM, would wait for a SIGCONT that never comes. A test-only pause
  ;; once the tree is frozen makes the moment certain.
  (let [script "trap 'exit 0' TERM; sleep 3016 & sleep 3016 & wait"
        mine #(processes (fn [cl] (or (str/ends-with? cl (str "-c " script)) (re-find #"(^|/)sleep 3016$" cl))))]
    (try
      (let [child (p/process {:out :discard :err :discard}
                             "bb" "-cp" (str (fs/absolutize "src")) "-e"
                             (str "(require 'formwork.proc) (alter-var-root #'formwork.proc/freeze-pause-ms (constantly 5000)) "
                                  "(formwork.proc/run \".\" [\"sh\" \"-c\" " (pr-str script) "] {:timeout-ms 600000})"))]
        (loop [n 0] (when (and (< n 200) (< (count (left nil 3016)) 2)) (Thread/sleep 50) (recur (inc n))))
        (is (= 2 (count (left nil 3016))) "both sleeps run")
        (stop! child)                     ; SIGTERM: formwork freezes the tree, then pauses
        (Thread/sleep 1500)
        (is (= 3 (count (frozen (mine)))) "the tree is frozen while formwork holds it")
        (.destroyForcibly (.toHandle ^java.lang.Process (:proc child)))   ; SIGKILL, mid-stop
        (Thread/sleep 1000)
        (is (empty? (frozen (mine))) "nothing is left frozen")
        (is (= 3 (count (mine))) "they run on, as when formwork is killed before any stop"))
      (finally
        (run! #(.destroyForcibly ^java.lang.ProcessHandle %) (mine))))))

(deftest flooding-test-output
  (let [dir (project! "flood" (assoc bb-project ".formwork.edn"
                                     "{:test {:command [\"sh\" \"-c\" \"yes 'a line of output' | head -c 30000000; echo; echo 'Ran 1 tests containing 1 assertions.'; echo '1 failures, 0 errors.'; exit 1\"]}}\n"))
        r (fw dir ["verify" "--force"])]
    (is (= 1 (:exit r)))
    (is (< (count (:out r)) 20000) "what reaches the agent stays small")
    (is (str/includes? (:out r) "1 failure"))))

;; ------------------------------------------------------------------ configuration during a session

(deftest configuration-changes-take-effect
  (let [dir (project! "reconf" bb-project)]
    (hook dir {:hook_event_name "SessionStart"})
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n(defn add [a b] (+ a b c))\n")
    (is (str/includes? (get-in (hook dir (edit-event dir "src/demo/core.clj")) [:json :hookSpecificOutput :additionalContext])
                       "Unresolved symbol: c"))
    (spit (str (fs/path dir ".formwork.edn")) "{:lint {:enabled false}}\n")
    (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n(defn add [a b] (+ a b d))\n")
    (is (nil? (:json (hook dir (edit-event dir "src/demo/core.clj")))) "the next event sees the new setting")))

(deftest project-files-cannot-switch-on-automatic-runs
  (let [dir (project! "trust" (assoc bb-project ".formwork.edn" "{:verify {:auto :batch}}\n"))]
    (testing "untrusted: the request is shown, not followed"
      (is (= "off" (:value (:verify/auto (settings dir)))))
      (is (str/includes? (:out (fw dir ["doctor"])) "`formwork trust` allows it"))
      (hook dir {:hook_event_name "SessionStart"})
      (spit (str (fs/path dir "src/demo/core.clj")) "(ns demo.core)\n\n(defn add [a b]\n  (- a b))\n")
      (is (nil? (:json (hook dir {:hook_event_name "PostToolBatch"}))) "no test run"))
    (testing "trusted: followed"
      (is (str/includes? (:out (fw dir ["trust"])) "Trusted"))
      (is (= {:value "batch" :source "formwork" :trusted-by "`formwork trust`"} (dissoc (:verify/auto (settings dir)) :file)))
      (is (str/includes? (get-in (hook dir {:hook_event_name "PostToolBatch"}) [:json :hookSpecificOutput :additionalContext])
                         "Tests were run automatically")))
    (testing "a changed file needs trusting again"
      (spit (str (fs/path dir ".formwork.edn")) "{:verify {:auto :batch} :test {:command [\"sh\" \"-c\" \"echo surprise\"]}}\n")
      (is (= "off" (:value (:verify/auto (settings dir))))))
    (testing "the user can always switch it on"
      (is (= "batch" (:value (:verify/auto (settings dir {:extra {"FORMWORK_VERIFY" "batch"}}))))))))

;; ------------------------------------------------------------------ large projects

(deftest large-first-analysis-runs-in-the-background
  (let [n 320
        files (into {"bb.edn" "{:paths [\"src\"]}\n"}
                    (for [i (range n)] [(str "src/lib/m" i ".clj") (str "(ns lib.m" i ")\n\n(defn f [a b]\n  (+ a b))\n")]))
        dir (project! "large" files)]
    (is (= 0 (:exit (hook dir {:hook_event_name "SessionStart"}))))
    (let [sdir (first (fs/list-dir (state-root)))
          done? #(and (fs/exists? (fs/path sdir "analyzed.edn")) (not (fs/exists? (fs/path sdir "analyzing.edn"))))]
      (loop [i 0] (when (and (< i 600) (not (done?))) (Thread/sleep 100) (recur (inc i))))
      (is (done?) "the background analysis finished")
      (spit (str (fs/path dir "src/lib/use.clj")) "(ns lib.use (:require [lib.m300 :as m]))\n\n(defn g []\n  (m/f 1))\n")
      (is (str/includes? (:out (fw dir ["after-edit" "src/lib/use.clj"])) "lib.m300/f is called with 1 arg but expects 2")
          "and findings across namespaces use it"))))

;; ------------------------------------------------------------------ project boundary

(deftest tools-stay-inside-the-project
  (let [outside (project! "elsewhere" {"x.clj" "(ns x)\n\n(defn f [] 1)\n"})
        dir (project! "inside" (assoc bb-project ".git/HEAD" "ref: refs/heads/main\n"))
        target (str (fs/path outside "x.clj"))]
    (doseq [[args in] [[["replace-form" target "f"] "(defn f [] 2)"]
                       [["insert-form" target] "(defn g [] 3)"]
                       [["outline" target] ""]
                       [["format" target] ""]
                       [["replace-form" "../elsewhere/x.clj" "f"] "(defn f [] 2)"]]]
      (let [r (fw dir args {:in in})]
        (is (str/includes? (:out r) "only inside the project") (pr-str args))
        (is (= 1 (:exit r)))))
    (is (= "(ns x)\n\n(defn f [] 1)\n" (slurp target)))
    (testing "inside, the same tools work"
      (is (str/includes? (:out (fw dir ["replace-form" "src/demo/core.clj" "add"] {:in "(defn add [a b]\n  (+ b a))"}))
                         "Replaced defn add")))))

;; ------------------------------------------------------------------ telling the user

(deftest session-notices-are-told-once
  (let [dir (project! "notices" (assoc bb-project ".formwork.edn" "{:verify {:auto :batch} :format {:executable [\"zprint\"]}}\n"))
        no-kondo {:kondo? false}
        start #(get-in (hook dir {:hook_event_name "SessionStart"} %) [:json :systemMessage])]
    (testing "what keeps formwork from working, and what waits for consent, at the first session"
      (let [m (start no-kondo)]
        (is (str/includes? m "clj-kondo was not found"))
        (is (str/includes? m "`formwork setup` fetches it"))
        (is (str/includes? m "asks to run the project's tests automatically"))
        (is (str/includes? m "names a formatter program ({:format {:executable [\"zprint\"]}})"))))
    (testing "not at the next ones"
      (is (nil? (start no-kondo))))
    (testing "a changed request is told again"
      (spit (str (fs/path dir ".formwork.edn")) "{:verify {:auto :each}}\n")
      (is (= 1 (count (str/split-lines (start no-kondo))))))
    (testing "a program set to false runs nothing: nothing to consent to"
      (spit (str (fs/path dir ".formwork.edn")) "{:format {:executable false}}\n")
      (is (nil? (start no-kondo))))
    (testing "a project without anything to tell: no message"
      (let [ok (project! "quiet" bb-project)]
        (is (nil? (get-in (hook ok {:hook_event_name "SessionStart"}) [:json :systemMessage])))))))
