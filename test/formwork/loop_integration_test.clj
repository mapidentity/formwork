(ns formwork.loop-integration-test
  "The live loop end to end: a project process that reports through formwork-report (a
   stand-in watcher, test/loop/watcher.clj, polling every 100 ms), and the real launcher's
   hooks as Claude Code and Qwen Code call them. Part of `bb test:integration`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [cheshire.core :as json]
            [formwork.support :refer [*dirs* env fw hook project! with-temp-root]]))

(use-fixtures :each with-temp-root)

(def ^:private report-src (str (fs/absolutize "report/src")))
(def ^:private watcher-script (str (fs/absolutize "test/loop/watcher.clj")))

(defn- loop-dir [] (str (fs/path (:root *dirs*) "cache" "formwork" "loop")))

(defn- start-watcher!
  "Starts the stand-in watcher in `dir` and waits until it has said it watches."
  [dir]
  (let [proc (p/process {:dir dir :env (env) :out :string :err :out}
                        "bb" "-cp" (str "src:" report-src) watcher-script)]
    (loop [n 0]
      (cond
        (some #(str/includes? (slurp (str %)) ":watching") (fs/glob (loop-dir) "*.runtime.edn")) proc
        (> n 200) (throw (ex-info "the watcher did not start" {:out @(:out (p/destroy proc))}))
        :else (do (Thread/sleep 50) (recur (inc n)))))))

(defn- stop! [proc] (p/destroy-tree proc) @proc)

(def ^:private bb-project
  {"bb.edn" "{:paths [\"src\"]}\n"
   "src/demo/core.clj" "(ns demo.core)\n\n(defn add [a b]\n  (+ a b))\n"})

(def ^:private core "src/demo/core.clj")

(defn- edit!
  "The agent's edit tool writes `text`; then formwork's PostToolUse hook runs for session `sid`."
  [dir sid text]
  (spit (str (fs/path dir core)) text)
  (let [t0 (System/nanoTime)
        r (hook dir {:hook_event_name "PostToolUse" :session_id sid :tool_name "Edit"
                     :tool_input {:file_path (str (fs/path dir core))}})]
    (assoc r :ms (quot (- (System/nanoTime) t0) 1000000)
             :context (get-in r [:json :hookSpecificOutput :additionalContext]))))

(deftest loader-feedback-and-stopping
  (let [dir (project! "app" bb-project)
        _ (hook dir {:hook_event_name "SessionStart" :session_id "s1"})
        watcher (start-watcher! dir)]
    (try
      (testing "a change that loads: one line, next to the edit"
        (let [{:keys [context ms]} (edit! dir "s1" "(ns demo.core)\n\n(defn add [a b]\n  (+ a b 0))\n")]
          (is (str/includes? (str context) "loaded src/demo/core.clj as you left it") context)
          (is (str/includes? (str context) "\"test.watcher\", pid "))
          (is (< ms 3000))))
      (testing "a change that does not load: the project's error, with its position"
        (let [{:keys [context]} (edit! dir "s1" "(ns demo.core)\n\n(defn add [a b]\n  (plus a b))\n")]
          (is (str/includes? (str context) "failed to load src/demo/core.clj as you left it") context)
          (is (str/includes? (str context) "Unable to resolve symbol: plus"))))
      (testing "Stop: kept working once, then let go"
        (let [{:keys [json]} (hook dir {:hook_event_name "Stop" :session_id "s1"})]
          (is (= "block" (:decision json)))
          (is (str/includes? (:reason json) "failed to load src/demo/core.clj")))
        (is (= "" (:out (hook dir {:hook_event_name "Stop" :session_id "s1" :stop_hook_active true})))))
      (testing "another session is not told about this one's edits"
        (is (= "" (:out (hook dir {:hook_event_name "Stop" :session_id "s2"})))))
      (testing "unbalanced: the loader may see the agent's text before the repair; only the repaired text counts"
        (let [{:keys [context]} (edit! dir "s1" "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")]
          (is (str/includes? (str context) "line 4: added `)`"))
          (is (str/includes? (str context) "loaded src/demo/core.clj as you left it") context)
          (is (not (str/includes? (str context) "failed")) context)))
      (testing "a tool call that changed nothing (a refused edit) is not the agent's text"
        (let [ev {:session_id "s3" :tool_name "Edit" :tool_input {:file_path (str (fs/path dir core))}}
              ok (hook dir (assoc ev :hook_event_name "PostToolUse"))
              failed (hook dir (assoc ev :hook_event_name "PostToolUseFailure"))]
          (is (not (str/includes? (:out ok) "as you left it")) (:out ok))
          (is (not (str/includes? (:out failed) "as you left it")) (:out failed))))
      (testing "fixed: nothing at Stop"
        (is (= "" (:out (hook dir {:hook_event_name "Stop" :session_id "s1"})))))
      (testing "the developer's own save is not the agent's"
        (spit (str (fs/path dir core)) "(ns demo.core)\n\n(defn add [a b]\n  (undefined-fn a b))\n")
        (Thread/sleep 600)
        (let [{:keys [json]} (hook dir {:hook_event_name "Stop" :session_id "s1"})]
          (is (not= "block" (:decision json)))))
      (finally (stop! watcher)))))

(deftest pointing-with-the-next-prompt
  (let [dir (project! "app" (assoc bb-project "src/demo/views.clj"
                                   "(ns demo.views)\n\n(defn card [r]\n  [:div\n   [:h3 (:title r)]])\n"))
        watcher (start-watcher! dir)
        point! (fn [form]
                 @(p/process {:dir dir :env (env) :out :string :err :out}
                             "bb" "-cp" report-src "-e" (str "(require '[formwork.report :as r]) " form)))
        prompt (fn [sid] (get-in (hook dir {:hook_event_name "UserPromptSubmit" :session_id sid :prompt "make it smaller"})
                                 [:json :hookSpecificOutput :additionalContext]))]
    (try
      (point! "(r/pointed! {:file {:path \"src/demo/views.clj\" :line 5 :col 4} :var \"demo.views/card\"} {:via \"inspector\"})")
      (testing "attached to the developer's next message"
        (let [t (prompt "s1")]
          (is (str/includes? (str t) "src/demo/views.clj:5:4, inside (defn card …) at lines 3–5") t)
          (is (str/includes? (str t) "5 |    [:h3 (:title r)]"))))
      (testing "once, and to one session"
        (is (nil? (prompt "s1")))
        (is (nil? (prompt "s2")))
        ;; s2 ends: from here on s1 is the only session, and untargeted pointers are for it
        (hook dir {:hook_event_name "SessionEnd" :session_id "s2"}))
      (testing "not on a tool hook"
        (point! "(r/pointed! {:var \"demo.views/card\"})")
        (is (not (str/includes? (str (:context (edit! dir "s1" "(ns demo.core)\n\n(defn add [a b]\n  (+ b a))\n")))
                                "pointed")))
        (is (str/includes? (str (prompt "s1")) "var demo.views/card")))
      (testing "a shared value, bounded"
        (point! "(r/show! {:items (range)} {:label \"cart\"})")
        (let [t (prompt "s1")]
          (is (str/includes? (str t) "labelled \"cart\""))
          (is (str/includes? (str t) "47 48 49 ...)"))))
      (finally (stop! watcher)))))

(deftest choosing-the-session
  (let [dir (project! "app" bb-project)
        watcher (start-watcher! dir)
        hook-as (fn [harness label event]
                  (let [r (fw dir ["hook" "--harness" harness]
                              {:in (json/generate-string (merge {:cwd (str dir)} event))
                               :extra (when label {"FORMWORK_SESSION_LABEL" label})})]
                    (when (str/starts-with? (:out r) "{") (json/parse-string (:out r) true))))
        run-bb (fn [form]
                 (str/trim (:out @(p/process {:dir dir :env (env) :out :string :err :out}
                                             "bb" "-cp" report-src "-e"
                                             (str "(require '[formwork.report :as r]) " form)))))]
    (try
      (hook-as "claude-code" "the refactoring" {:hook_event_name "SessionStart" :session_id "cc-1"})
      (testing "one session: the project's tool sees it, and an untargeted pointer reaches it"
        (is (= "[[\"cc-1\" \"claude-code\" \"the refactoring\"]]"
               (run-bb "(prn (mapv (juxt :session :harness :label) (r/sessions)))")))
        (run-bb "(r/pointed! {:var \"demo.core/add\"})")
        (is (str/includes? (str (get-in (hook-as "claude-code" nil {:hook_event_name "UserPromptSubmit" :session_id "cc-1" :prompt "x"})
                                        [:hookSpecificOutput :additionalContext]))
                           "var demo.core/add")))
      (hook-as "qwen-code" nil {:hook_event_name "SessionStart" :session_id "qw-1"})
      (testing "two sessions: an untargeted pointer reaches no agent; the developer is told"
        (run-bb "(r/pointed! {:var \"demo.core/add\"} {:via \"inspector\"})")
        (let [out (hook-as "claude-code" nil {:hook_event_name "UserPromptSubmit" :session_id "cc-1" :prompt "x"})]
          (is (nil? (get-in out [:hookSpecificOutput :additionalContext])))
          (is (str/includes? (str (:systemMessage out)) "went to no agent"))
          (is (str/includes? (str (:systemMessage out)) "qwen-code"))))
      (testing "the project's tool names the session"
        (run-bb "(r/pointed! {:var \"demo.core/add\"} {:to {:session (:session (first (filter #(= \"qwen-code\" (:harness %)) (r/sessions))))}})")
        (is (nil? (get-in (hook-as "claude-code" nil {:hook_event_name "UserPromptSubmit" :session_id "cc-1" :prompt "x"})
                          [:hookSpecificOutput :additionalContext])))
        (is (str/includes? (str (get-in (hook-as "qwen-code" nil {:hook_event_name "UserPromptSubmit" :session_id "qw-1" :prompt "x"})
                                        [:hookSpecificOutput :additionalContext]))
                           "var demo.core/add")))
      (testing "a session that ends is no longer listed"
        (let [r (fw dir ["hook"] {:in (json/generate-string {:cwd dir :hook_event_name "SessionEnd" :session_id "qw-1"})})]
          (is (= {:exit 0 :out ""} r) "the hook says nothing and succeeds"))
        (is (= "[\"cc-1\"]" (run-bb "(prn (mapv :session (r/sessions)))")))
        (run-bb "(r/pointed! {:var \"demo.core/add\"} {:via \"again\"})")
        (is (str/includes? (str (get-in (hook-as "claude-code" nil {:hook_event_name "UserPromptSubmit" :session_id "cc-1" :prompt "x"})
                                        [:hookSpecificOutput :additionalContext]))
                           "via \"again\"")))
      (finally (stop! watcher)))))

(deftest nothing-changes-without-a-reporting-process
  (let [dir (project! "app" bb-project)]
    (hook dir {:hook_event_name "SessionStart" :session_id "s1"})
    (let [{:keys [context]} (edit! dir "s1" "(ns demo.core)\n\n(defn add [a b]\n  (+ a b)\n")]
      (is (str/includes? (str context) "added `)`") "the checks as before")
      (is (not (str/includes? (str context) "project's"))))
    (is (= "" (:out (hook dir {:hook_event_name "UserPromptSubmit" :session_id "s1" :prompt "hi"}))))
    (is (= "" (:out (hook dir {:hook_event_name "Stop" :session_id "s1"}))))
    (is (not (fs/exists? (loop-dir))) "no loop directory is created")
    (is (str/includes? (:out (fw dir ["doctor"])) "Reports: none"))))

(deftest the-loop-can-be-switched-off
  (let [dir (project! "app" bb-project)
        watcher (start-watcher! dir)]
    (try
      (spit (str (fs/path dir core)) "(ns demo.core)\n\n(defn add [a b]\n  (plus a b))\n")
      (let [r (hook dir {:hook_event_name "PostToolUse" :session_id "s1" :tool_name "Edit"
                         :tool_input {:file_path (str (fs/path dir core))}}
                    {:extra {"FORMWORK_LOOP" "off"}})]
        (is (not (str/includes? (:out r) "project's"))))
      (is (str/includes? (:out (fw dir ["doctor"] {:extra {"FORMWORK_LOOP" "off"}})) "Live loop: disabled"))
      (finally (stop! watcher)))))

(deftest a-session-opened-before-the-application
  ;; found in the security review: a session was registered only while a process of its project
  ;; reported, so one opened first did not count when the developer then pointed
  (let [dir (project! "app" bb-project)
        registry (fn [] (set (map #(str (fs/file-name %)) (fs/glob (fs/path (loop-dir) "sessions") "*.edn"))))]
    (fs/create-dirs (loop-dir))
    (fs/set-posix-file-permissions (loop-dir) "rwx------")
    (hook dir {:hook_event_name "SessionStart" :session_id "early-1"})
    (hook dir {:hook_event_name "SessionStart" :session_id "early-2"})
    (is (= #{"early-1.edn" "early-2.edn"} (registry)) "registered with no application running")
    (let [watcher (start-watcher! dir)]
      (try
        @(p/process {:dir dir :env (env) :out :string :err :out}
                    "bb" "-cp" report-src "-e"
                    "(require '[formwork.report :as r]) (r/pointed! {:var \"demo.core/add\"} {:via \"repl\"})")
        (let [r (hook dir {:hook_event_name "UserPromptSubmit" :session_id "early-1" :prompt "x"})]
          (is (nil? (get-in r [:json :hookSpecificOutput :additionalContext]))
              "two sessions, no choice: the pointer is not taken by the first to ask")
          (is (str/includes? (str (get-in r [:json :systemMessage])) "went to no agent")))
        (finally (stop! watcher))))))
