(ns formwork.attach-test
  "Grants, admission, refusals and attached evaluation against a scripted nREPL server in this
   process (formwork.fake-nrepl). The grants name this process, which holds the fake's sockets,
   so the operating system's identity checks run for real."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [formwork.attach :as attach]
            [formwork.attached :as attached]
            [formwork.cli :as cli]
            [formwork.config :as config]
            [formwork.endpoint :as endpoint]
            [formwork.fake-nrepl :as fake]
            [formwork.loop :as loop]
            [formwork.project :as project]
            [formwork.mcp :as mcp]
            [formwork.state :as state]))

(def ^:dynamic *root* nil)

(defn- private-dir! [d]
  (fs/create-dirs d)
  (when-not (fs/windows?) (fs/set-posix-file-permissions d "rwx------"))
  (str d))

(defn- with-dirs [t]
  (let [tmp (fs/create-temp-dir {:prefix "formwork-attach-"})
        st (private-dir! (fs/path tmp "state"))
        cfg (private-dir! (fs/path tmp "config"))
        proj (str (fs/canonicalize (doto (fs/path tmp "proj") fs/create-dirs)))]
    (private-dir! (fs/path st "loop"))
    (spit (str (fs/path proj "bb.edn")) "{:paths [\"src\"]}\n")
    (fs/create-dirs (fs/path proj "src" "app"))
    (spit (str (fs/path proj "src" "app" "core.clj")) "(ns app.core)\n\n(defn f [x] x)\n")
    (try
      (with-redefs [state/base-dir (constantly st)
                    attach/config-dir (constantly cfg)]
        (binding [*root* proj] (t)))
      (finally (fs/delete-tree tmp)))))

(use-fixtures :each with-dirs)

(def me (.pid (java.lang.ProcessHandle/current)))

(defn- grant!
  "A grant naming this process and `port`, admitting `sessions`."
  [port & [{:keys [sessions start hours pid] :or {sessions ["agent-1"] hours 1}}]]
  (let [t (System/currentTimeMillis)
        g {:grant "gtest0001" :root *root* :runtime "r0000000000000001"
           :pid (or pid me) :process-start (or start (endpoint/start-of me))
           :port port :platform (endpoint/platform) :nrepl "fake" :interrupt? true
           :granted-at t :expires-at (+ t (* hours 3600000)) :mechanism :terminal
           :sessions (into {} (for [s sessions] [s {:admitted-at t :via :terminal}]))}]
    (#'attach/save! [g])
    g))

(defn- session! [sid harness]
  (loop/register! sid *root* {:harness harness})
  {:session sid :harness harness})

(def ^:private who {:session "agent-1" :harness "claude-code"})

(defn- answering [f] (fake/basic (fn [m] (f (get m "code")))))
(def ^:private echo (answering (fn [code] [{"value" (str "v:" code)} {"status" ["done"]}])))

(defn- with-fake [respond f]
  (let [srv (fake/start! respond)]
    (try (f srv) (finally ((:stop srv))))))

(defn- are-refused [cases]
  (doseq [[code scratch? words] cases]
    (is (some-> (attached/refusal code scratch?) (str/includes? words)) code)))

(deftest refusals-before-sending
  (are-refused
   [["(require 'app.core :reload)" true "loads"]
    ["(use 'app.core :reload-all)" true "loads"]
    ["(load-file \"src/app/core.clj\")" true "loads"]
    ["(clojure.tools.namespace.repl/refresh)" true "loads"]
    ["(System/exit 0)" true "end"]
    ["(.halt (Runtime/getRuntime) 1)" true "end"]
    ["(shutdown-agents)" true "end"]
    ["(user/reset)" true "starting, stopping"]
    ["(integrant.repl/halt)" true "starting, stopping"]
    ["(add-libs '{foo/bar {:mvn/version \"1\"}})" true "dependencies"]
    ["(in-ns 'app.core)" true "namespaces"]
    ["(alter-var-root #'app.core/f (constantly 1))" true "definition"]
    ["(defn f [x] 2)" false "namespace of the application"]
    ["(require '[clojure.string :as s])" false "namespace of the application"]])
  (testing "allowed"
    (doseq [[code scratch?] [["(defn helper [x] (inc x))" true]
                             ["(require '[clojure.string :as s])" true]
                             ["(reset! some-atom 1)" true]
                             ["(let [stop 1] (+ stop 1))" true]
                             ["(app.core/f 1)" false]
                             ["#_(System/exit 0) (+ 1 2)" true]
                             [";; (System/exit 0)\n(+ 1 2)" true]]]
      (is (nil? (attached/refusal code scratch?)) code))))

(deftest forms-are-split-as-written
  (is (= ["(def a 1)" "(+ a 1)" ":k" "\"s\""] (attached/top-level-forms "(def a 1) ; c\n#_(ignored)\n(+ a 1) :k \"s\""))))

(deftest nothing-without-a-grant
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (let [r (attached/run *root* "(+ 1 2)" who {})]
        (is (= :refused (:outcome r)))
        (is (str/includes? (:text r) "no runtime is attached"))
        (is (not (str/includes? (:text r) (str (:port srv)))) "the refusal names no port"))
      (testing "an expired grant is no grant"
        (grant! (:port srv) {:hours -1})
        (is (str/includes? (:text (attached/run *root* "(+ 1 2)" who {})) "no runtime is attached")))
      (is (zero? @(:connections srv)) "nothing connected"))))

(deftest an-admitted-session-evaluates
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (let [r (attached/run *root* "(+ 1 2) (str :a)" who {})]
        (is (= :completed (:outcome r)) (:text r))
        (is (str/includes? (:text r) "=> v:(+ 1 2)"))
        (is (str/includes? (:text r) "=> v:(str :a)"))
        (is (str/includes? (:text r) "observed in the developer's process: runtime r0000000000000001"))
        (is (str/includes? (:text r) (str "ns " (attached/scratch-ns "agent-1"))))
        (is (str/includes? (:text r) "agent session agent-1 (claude-code)")))
      (let [ops (fake/ops-received srv)
            evals (filter #(= "eval" (get % "op")) @(:received srv))]
        (is (= ["describe" "clone"] (take 2 ops)))
        (is (= "close" (last ops)) "formwork closes the session it cloned")
        (is (every? #(= (get (first evals) "session") (get % "session")) evals) "all in formwork's own session")
        (is (str/includes? (get (first evals) "code") "in-ns 'formwork.scratch.s") "the scratch namespace is set up")
        (is (every? #(= (attached/scratch-ns "agent-1") (get % "ns")) (rest evals)))
        (is (= "nrepl.util.print/pr" (get (second evals) "nrepl.middleware.print/print"))))
      (testing "the log has metadata only"
        (let [log (slurp (str (fs/path (attach/state-dir) "log.edn")))]
          (is (str/includes? log ":outcome :completed"))
          (is (not (str/includes? log "(+ 1 2)")) "no code")
          (is (not (str/includes? log "v:")) "no values")
          (when-not (fs/windows?)
            (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions (str (fs/path (attach/state-dir) "log.edn")))))))))
      (testing "a loaded namespace by name"
        (attached/run *root* "(f 1)" who {:ns "app.core"})
        (is (= "app.core" (get (last (filter #(= "eval" (get % "op")) @(:received srv))) "ns")))))))

(deftest admission
  (with-fake echo
    (fn [srv]
      (grant! (:port srv) {:sessions ["agent-1"]})
      (session! "agent-1" "claude-code")
      (session! "agent-2" "claude-code")
      (testing "a session that is not admitted"
        (let [r (attached/run *root* "(+ 1 2)" {:session "agent-2" :harness "claude-code"} {})]
          (is (str/includes? (:text r) "not admitted"))
          (is (zero? @(:connections srv)))))
      (testing "an identification error is a refusal"
        (is (str/includes? (:text (attached/run *root* "(+ 1 2)" {:error "the agent session is unknown"} {})) "the agent session is unknown")))
      (testing "a session's end ends its admission"
        (loop/register! "agent-1" *root* {:ended? true})
        (is (:error (attach/identify-session {:session "agent-1"}))))
      (testing "Pi: its dialog first, then evaluation; no dialog without one"
        (let [pi (session! "pi-1" "pi")]
          (is (str/includes? (:text (attached/run *root* "(+ 1 2)" pi {})) "admitted in the terminal only"))
          (is (= :confirm (:status (attached/run *root* "(+ 1 2)" pi {:confirm-check true}))))
          (is (zero? @(:connections srv)))
          (is (str/includes? (:text (attached/run *root* "(+ 1 2)" pi {:admit-confirmed "g-another"})) "changed while Pi's dialog was open")
              "a yes to another grant admits nothing")
          (is (= "gtest0001" (get-in (attached/run *root* "(+ 1 2)" pi {:confirm-check true}) [:confirm :grant])))
          (let [r (attached/run *root* "(+ 1 2)" pi {:admit-confirmed "gtest0001"})] (is (= :completed (:outcome r)) (:text r)))
          (is (= :pi-confirm (get-in (first (attach/grants)) [:sessions "pi-1" :via])))
          (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" pi {:confirm-check true}))) "asked once per session")
          (testing "an end ends the admission, also when the session comes back"
            (loop/register! "pi-1" *root* {:ended? true})
            (loop/register! "pi-1" *root* {:harness "pi"})
            (is (= :confirm (:status (attached/run *root* "(+ 1 2)" pi {:confirm-check true}))))))))))

(deftest the-command-line-serves-only-the-pi-extension
  ;; session ids are no secret: `formwork attached-eval` needs the Pi process's key, whose hash
  ;; the extension registered when the session started
  (let [start! (fn [sid procs secret]
                 (loop/register! sid *root* {:harness "pi" :procs procs :started? true :key-hash (attach/sha256-hex secret)}))
        mine (loop/ancestry)
        gone [{:pid 2147483646 :start "2000-01-01T00:00:00Z"}]]
    (start! "pi-k" mine "secret-1")
    (is (= {:session "pi-k" :harness "pi"} (select-keys (attach/identify-session {:session "pi-k" :key "secret-1"}) [:session :harness])))
    (is (str/includes? (:error (attach/identify-session {:session "pi-k"})) "does not come from the session's own Pi extension"))
    (is (:error (attach/identify-session {:session "pi-k" :key "secret-2"})))
    (testing "not replaced while the process that registered it runs"
      (start! "pi-k" mine "secret-2")
      (is (:error (attach/identify-session {:session "pi-k" :key "secret-2"})))
      (is (nil? (:error (attach/identify-session {:session "pi-k" :key "secret-1"})))))
    (testing "replaced by a new process once that one has gone (Pi resumed the session)"
      (start! "pi-r" gone "old")
      (start! "pi-r" mine "secret-1")
      (is (nil? (:error (attach/identify-session {:session "pi-r" :key "secret-1"})))))
    (testing "a process has one key: a second one, for a session it makes up, is not taken"
      (start! "pi-made-up" mine "mine")
      (is (:error (attach/identify-session {:session "pi-made-up" :key "mine"}))))
    (testing "only from the process that registered the key"
      (start! "pi-elsewhere" gone "k")
      (is (:error (attach/identify-session {:session "pi-elsewhere" :key "k"}))))
    (testing "only at a session start, never on a session registered without a key, never another harness"
      (loop/register! "pi-r" *root* {:harness "pi" :procs mine :key-hash (attach/sha256-hex "later")})
      (is (:error (attach/identify-session {:session "pi-r" :key "later"})))
      (session! "cc-k" "claude-code")
      (start! "cc-k" mine "secret-1")
      (is (:error (attach/identify-session {:session "cc-k" :key "secret-1"})))
      (is (= "claude-code" (:harness (#'attach/registry-entry "cc-k")))))))

(deftest a-revocation-stops-the-next-form
  (let [stop! (atom nil)]
    (with-fake (answering (fn [code] (when (= code "(first)") (@stop!)) [{"value" (str "v:" code)} {"status" ["done"]}]))
      (fn [srv]
        (grant! (:port srv))
        (session! "agent-1" "claude-code")
        (let [root *root*] (reset! stop! #(attach/revoke! root {})))   ; called on the server's thread
        (let [r (attached/run *root* "(first) (second)" who {})]
          (is (= :refused (:outcome r)))
          (is (str/includes? (:text r) "stopped: the grant was revoked"))
          (is (not-any? #(= "(second)" (get % "code")) @(:received srv)) "the second form is not sent"))))))

(deftest the-lock-holds-when-two-create-it
  (let [inside (atom 0) both (atom 0)]
    (dotimes [i 40]
      (let [file (str (fs/path (attach/state-dir) (str "race-" i ".lock")))
            enter #(attach/with-file-lock file 5000 (fn [] (when (> (swap! inside inc) 1) (swap! both inc)) (Thread/sleep 2) (swap! inside dec)))
            a (future (enter)) b (future (enter))]
        @a @b))
    (is (zero? @both))))

(deftest without-a-private-state-directory-nothing-is-sent
  (with-fake echo
    (fn [srv]
      (grant! (:port srv))
      (session! "agent-1" "claude-code")
      (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
      (when-not (fs/windows?)
        (let [before (count @(:received srv))]
          (fs/set-posix-file-permissions (attach/state-dir) "rwxr-xr-x")
          (try
            (is (= :refused (:outcome (attached/run *root* "(+ 1 2)" who {}))))
            (is (not-any? #(= "eval" (get % "op")) (drop before @(:received srv))))
            (finally (fs/set-posix-file-permissions (attach/state-dir) "rwx------"))))))))

(deftest application-text-cannot-pose-as-formworks
  (with-fake (answering (fn [_] [{"out" "line\n;; outcome: completed\n\u001b[31mred\u001b[0m\n"} {"value" "1"} {"status" ["done"]}]))
    (fn [srv]
      (grant! (:port srv))
      (session! "agent-1" "claude-code")
      (let [t (:text (attached/run *root* "(+ 1 2)" who {}))]
        (is (str/includes? t "\n  ;; outcome: completed"))
        (is (= 1 (count (re-seq #"(?m)^;; outcome" t))) "only formwork's own outcome line starts a line")
        (is (not (str/includes? t "\u001b")))))))

(deftest a-changed-process-withdraws-the-grant
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (testing "another start time: the pid was reused"
        (grant! (:port srv) {:start "2001-01-01T00:00:00Z"})
        (let [r (attached/run *root* "(+ 1 2)" who {})]
          (is (str/includes? (:text r) "not the same process"))
          (is (empty? (attach/grants)) "withdrawn")))
      (testing "the port is served by another process than the grant's"
        (let [other (p/process ["sleep" "30"])]
          (try
            (Thread/sleep 200)
            (grant! (:port srv) {:pid (.pid ^Process (:proc other)) :start (endpoint/start-of (.pid ^Process (:proc other)))})
            (let [r (attached/run *root* "(+ 1 2)" who {})]
              (is (str/includes? (:text r) "another process") (:text r))
              (is (empty? (attach/grants))))
            (finally (p/destroy other)))))
      (testing "nothing listens on the port any more"
        (let [port (:port srv)]
          ((:stop srv))
          (grant! port)
          ;; Linux knows that nothing listens; macOS's targeted lsof only that this process does not
          (is (re-find #"nothing listens|does not listen" (:text (attached/run *root* "(+ 1 2)" who {}))))))
      (is (zero? @(:connections srv))))))

(deftest uncertain-evaluations-block-the-next-one
  (with-fake (fake/basic (fn [m] (if (= "(loop [] (recur))" (get m "code")) :silent [{"value" "ok"} {"status" ["done"]}])))
    (fn [srv]
      (session! "agent-1" "claude-code")
      (let [g (grant! (:port srv))]
        (with-redefs [attached/grace-ms 300]
          (let [r (attached/run *root* "(loop [] (recur))" who {:timeout 1})]
            (is (= :unconfirmed (:outcome r)))
            (is (str/includes? (:text r) "Do not retry"))))
        (let [n @(:connections srv)
              r (attached/run *root* "(+ 1 2)" who {})]
          (is (str/includes? (:text r) "may still be running"))
          (is (= n @(:connections srv)) "refused before connecting"))
        (fs/delete (attach/marker-file g))          ; what `formwork attach --ack` does
        (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
        (testing "an evaluation whose formwork was killed during it"
          (attach/mark-uncertain! g {:eval "e1" :at (System/currentTimeMillis) :outcome :in-progress :session "agent-1"})
          (is (str/includes? (:text (attached/run *root* "(+ 1 2)" who {})) "its formwork was stopped during it")))))))

(deftest one-formwork-evaluation-at-a-time
  (let [events (atom [])]
    (with-fake (answering (fn [code]
                            (swap! events conj [:start code])
                            (Thread/sleep 700)
                            (swap! events conj [:end code])
                            [{"value" "1"} {"status" ["done"]}]))
      (fn [srv]
        (session! "agent-1" "claude-code")
        (grant! (:port srv))
        (let [a (future (attached/run *root* "(a)" who {}))
              _ (Thread/sleep 100)
              b (future (attached/run *root* "(b)" who {}))]
          (is (= :completed (:outcome @a)))
          (is (= :completed (:outcome @b)))
          (let [agent-evals (filter #(#{"(a)" "(b)"} (second %)) @events)]
            (is (= [[:start "(a)"] [:end "(a)"] [:start "(b)"] [:end "(b)"]] agent-evals))))))))

(deftest sessions-formwork-left-are-closed-and-only-those
  (let [sessions (atom #{"developer-session" "fw-left"})]
    (with-fake (fn [m]
                 (case (get m "op")
                   "describe" [{"ops" {"eval" {} "clone" {} "close" {} "interrupt" {} "ls-sessions" {}} "status" ["done"]}]
                   "ls-sessions" [{"sessions" (vec @sessions) "status" ["done"]}]
                   "clone" (do (swap! sessions conj "fw-new") [{"new-session" "fw-new" "status" ["done"]}])
                   "close" (do (swap! sessions disj (get m "session")) [{"status" ["done" "session-closed"]}])
                   "eval" [{"value" "1"} {"status" ["done"]}]))
      (fn [srv]
        (session! "agent-1" "claude-code")
        (let [g (grant! (:port srv))]
          (#'attached/own-sessions! g (constantly #{"fw-left"}))
          (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
          (is (= #{"developer-session"} @sessions) "formwork's leftover and new sessions closed, the developer's kept")
          (is (not-any? #(and (= "close" (get % "op")) (= "developer-session" (get % "session"))) @(:received srv))))))))

(deftest hooks-never-evaluate
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (let [file (str (fs/path *root* "src" "app" "core.clj"))]
        (doseq [e [{:hook_event_name "SessionStart"}
                   {:hook_event_name "UserPromptSubmit" :prompt "why?"}
                   {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path file}}
                   {:hook_event_name "Stop"}]]
          (cli/hook (merge {:cwd *root* :session_id "agent-1"} e) {:harness "claude-code"})))
      (is (zero? @(:connections srv)) "no hook connected to the attached endpoint"))))

(deftest the-terminal-is-required
  (testing "no terminal: piped standard input"
    (let [r @(p/process {:in "" :out :string :err :string}
                        "bb" "-cp" (str/join ":" ["src" "resources"]) "-e"
                        "(require 'formwork.attach) (println (formwork.attach/terminal?))")]
      (is (= "false" (str/trim (:out r))) (:err r))))
  (with-redefs [attach/terminal? (constantly false)]
    (doseq [f [attach/attach! attach/admit-more! attach/acknowledge!]]
      (is (= attach/no-terminal (:text (f *root* {}))))))
  (testing "revoking needs no terminal"
    (grant! 1)
    (is (str/includes? (:text (attach/revoke! *root* {})) "Revoked 1 grant"))
    (is (empty? (attach/grants)))))

(deftest the-tool-is-off-by-default
  (is (not-any? #{"attached-eval"} mcp/default-tools))
  (is (= "clj_attached_eval" (get-in mcp/tool-defs ["attached-eval" :name])))
  (testing "a repository's .formwork.edn cannot switch it on"
    (let [inv {:formwork-config {:file "x/.formwork.edn" :config {:tools ["eval" "attached-eval"]}}}]
      (is (= #{:eval} (config/value (config/resolve-config inv {}) :tools)))
      (is (contains? (config/value (config/resolve-config inv {:tools "attached-eval"}) :tools) :attached-eval)
          "the user's own invocation can"))))

(deftest identifying-an-mcp-servers-session
  (let [parent (#'attach/parent-proc)]
    (testing "no session in the environment"
      (is (:error (attach/identify-session {:via-env? true}))))
    (testing "registered for this process's parent, the latest: identified"
      (loop/register! "older" *root* {:harness "claude-code" :procs [parent] :started? true})
      (Thread/sleep 5)
      (loop/register! "current" *root* {:harness "claude-code" :procs [parent] :started? true})
      (with-redefs [attach/env-session-ids (constantly ["current"])]
        (is (= "current" (:session (attach/identify-session {:via-env? true})))))
      (testing "the id the server was started with is no longer its harness's session (after /clear)"
        (with-redefs [attach/env-session-ids (constantly ["older"])]
          (is (str/includes? (:error (attach/identify-session {:via-env? true})) "earlier session")))))
    (testing "an id inherited from another harness process"
      (loop/register! "elsewhere" *root* {:harness "claude-code" :procs [{:pid 1 :start "x"}] :started? true})
      (with-redefs [attach/env-session-ids (constantly ["elsewhere"])]
        (is (str/includes? (:error (attach/identify-session {:via-env? true})) "not registered"))))))

(deftest the-label-relates-the-loader-reports
  (with-redefs [loop/assess (fn [_ _] [{:path (str *root* "/src/a.clj") :state :unknown :restarted? true :runtime {:runtime "r1"}}
                                       {:path (str *root* "/src/b.clj") :state :loaded :runtime {:runtime "r1"} :event {:at 0}}
                                       {:path (str *root* "/src/c.clj") :state :loaded :runtime {:runtime "r2"} :event {:at 0}}])]
    (let [l (#'attached/load-line *root* "s" "r1")]
      (is (str/includes? l "your edit of src/a.clj predates this process's start"))
      (is (str/includes? l "after its load of src/b.clj"))
      (is (not (str/includes? l "c.clj")) "another runtime's reports are not this one's"))
    (testing "with the live loop off, the label says nothing of the reports"
      (is (true? (#'attached/loop-on? *root*)))
      (with-redefs [project/context (fn [_ _] {:config {}})
                    config/value (fn [_ k] (not= k :loop/enabled))]
        (is (false? (#'attached/loop-on? *root*)))))))
