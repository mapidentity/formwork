(ns formwork.attach-test
  "Grants, admission, refusals and attached evaluation against a scripted nREPL server in this
   process (formwork.fake-nrepl). The grants name this process, which holds the fake's sockets,
   so the operating system's identity checks run for real."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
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
            [formwork.repair :as repair]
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

(deftest var-and-namespace-changes-are-judged-by-their-target
  ;; since 0.5.1: accepted in the session's own scratch namespace, refused elsewhere, and refused
  ;; when the text does not show the target
  (let [own "formwork.scratch.s12345678"
        refused? (fn [code scratch? words]
                   (let [r (attached/refusal code scratch? own)]
                     (is (and r (str/includes? r words)) (str code " -> " r))))]
    (testing "refused: another namespace's var or namespace"
      (doseq [[code words] [["(ns-unmap 'app.core 'f)" "outside your scratch namespace"]
                            ["(ns-unmap (find-ns 'app.core) 'f)" "outside"]
                            ["(ns-unalias (the-ns 'app.core) 'str)" "outside"]
                            ["(ns-unmap 'formwork.scratch.s99999999 'f)" "outside"]
                            ["(intern 'app.core 'x 1)" "outside"]
                            ["(clojure.lang.Var/intern (the-ns 'app.core) 'x 1)" "outside"]
                            ["(alter-var-root #'app.core/f (constantly 1))" "definition of the application"]
                            ["(alter-var-root (var clojure.core/*print-level*) (constantly nil))" "outside"]
                            ["(alter-meta! #'app.core/f assoc :private true)" "outside"]
                            ["(.bindRoot #'app.core/f 1)" "outside"]
                            ["(.unmap (the-ns 'app.core) 'f)" "outside"]
                            ["(with-redefs [app.core/g (constantly 1)] (app.core/f))" "every thread"]
                            ["(with-redefs [slurp (fn [_] \"\")] (app.core/f))" "every thread"]
                            ["(with-redefs-fn {#'app.core/g (constantly 1)} f)" "outside"]]]
        (refused? code true words)))
    (testing "refused: a target the text does not show"
      (doseq [[code words] [["(ns-unmap some-ns 'f)" "cannot tell"]
                            ["(alter-var-root v inc)" "cannot tell"]
                            ["(alter-var-root #'helper inc)" (str "#'" own "/name")]
                            ["(alter-var-root #'*print-length* (constantly nil))" "cannot tell"]
                            ["(with-redefs-fn bindings f)" "cannot tell"]]]
        (refused? code true words)))
    (testing "refused in an application namespace (the ns parameter): *ns* is the application's"
      (refused? "(ns-unmap *ns* 'helper)" false "outside")
      (refused? "(intern *ns* 'x 1)" false "outside"))
    (testing "refused: reflection into private members, and removing a namespace by interop"
      (refused? "(.setAccessible fld true)" true "private fields")
      (refused? "(clojure.lang.Namespace/remove 'app.core)" true "loads or unloads"))
    (testing "accepted: the agent's own scratch namespace"
      (doseq [code ["(def probe inc) (alter-var-root #'probe (constantly dec))"
                    "(intern *ns* 'b1 1)"
                    "(ns-unmap *ns* 'helper)"
                    (str "(ns-unmap '" own " 'helper)")
                    (str "(alter-var-root #'" own "/probe (constantly dec))")
                    "(declare ^:dynamic *x*) (alter-var-root #'*x* (constantly 1))"
                    "(defn helper [] 1) (with-redefs [helper (constantly 2)] (helper))"
                    (str "(with-redefs-fn {#'" own "/g (constantly 1)} f)")
                    "(alter-meta! some-atom assoc :seen true)"
                    "(reset! some-atom 1)"]]
        (is (nil? (attached/refusal code true own)) code)))
    (testing "without a known session, only *ns* names the scratch namespace"
      (is (nil? (attached/refusal "(ns-unmap *ns* 'helper)" true)))
      (is (some? (attached/refusal (str "(ns-unmap '" own " 'helper)") true))))))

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

(deftest a-call-may-change-its-own-scratch-namespace-only
  ;; the session's own scratch namespace, by its full name, is accepted and sent; another
  ;; namespace's var is refused before anything is sent
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (let [own (attached/scratch-ns "agent-1")
            r (attached/run *root* (str "(ns-unmap '" own " 'helper)") who {})]
        (is (= :completed (:outcome r)) (:text r))
        (is (str/includes? (:text r) (str "=> v:(ns-unmap '" own " 'helper)"))))
      (let [sent (count @(:received srv))
            r (attached/run *root* "(ns-unmap 'app.core 'f)" who {})]
        (is (= :refused (:outcome r)))
        (is (str/includes? (:text r) "outside your scratch namespace (formwork.scratch.s"))
        (is (= sent (count @(:received srv))) "nothing was sent")))))

(deftest admission
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (session! "agent-2" "claude-code")
      (grant! (:port srv) {:sessions ["agent-1"]})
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
   (with-redefs [endpoint/reads-a-terminal? (constantly true)]   ; Pi in a terminal (reading-a-terminal)
    (start! "pi-k" mine "secret-1")
    (is (= {:session "pi-k" :harness "pi"} (select-keys (attach/identify-session {:session "pi-k" :key "secret-1"}) [:session :harness])))
    (is (str/includes? (:error (attach/identify-session {:session "pi-k"})) "does not come from the session's own Pi extension"))
    (is (:error (attach/identify-session {:session "pi-k" :key "secret-2"})))
    (testing "not replaced while the process that registered it runs"
      (start! "pi-k" mine "secret-2")
      (is (:error (attach/identify-session {:session "pi-k" :key "secret-2"})))
      (is (nil? (:error (attach/identify-session {:session "pi-k" :key "secret-1"})))))
    (testing "replaced by a new process once that one has gone (Pi resumed the session), which is admitted anew"
      (start! "pi-r" gone "old")
      (let [g (grant! 1 {:sessions ["pi-r"]})]
        (is (attach/admitted? g "pi-r"))
        (Thread/sleep 3)
        (start! "pi-r" mine "secret-1")
        (is (nil? (:error (attach/identify-session {:session "pi-r" :key "secret-1"}))))
        (is (not (attach/admitted? (attach/current (:grant g)) "pi-r")) "the old process's admission does not pass")))
    (testing "also on a session first noted after it started (the loop's directory came later)"
      (loop/register! "pi-late" *root* {:harness "pi" :procs mine :key-hash (attach/sha256-hex "secret-1")})
      (is (nil? (:error (attach/identify-session {:session "pi-late" :key "secret-1"})))))
    (testing "only from Pi in a terminal: a command an agent runs reads none"
      (with-redefs [endpoint/reads-a-terminal? (constantly false)]
        (is (str/includes? (:error (attach/identify-session {:session "pi-k" :key "secret-1"})) "not running in a terminal"))))
    (testing "a process has one key: a second one, for a session it makes up, is not taken"
      (start! "pi-made-up" mine "mine")
      (is (:error (attach/identify-session {:session "pi-made-up" :key "mine"}))))
    (testing "only from the process that registered the key"
      (start! "pi-elsewhere" gone "k")
      (is (:error (attach/identify-session {:session "pi-elsewhere" :key "k"}))))
    (testing "replaced only at a session start, never on a session registered without a key, never another harness"
      (loop/register! "pi-r" *root* {:harness "pi" :procs mine :key-hash (attach/sha256-hex "later")})
      (is (:error (attach/identify-session {:session "pi-r" :key "later"})))
      (session! "cc-k" "claude-code")
      (start! "cc-k" mine "secret-1")
      (is (:error (attach/identify-session {:session "cc-k" :key "secret-1"})))
      (is (= "claude-code" (:harness (#'attach/registry-entry "cc-k"))))))))

(deftest reading-a-terminal
  (let [piped (p/process ["cat"])]
    (try (is (false? (endpoint/reads-a-terminal? {:pid (.pid ^Process (:proc piped))})) "a pipe is no terminal")
         (finally (p/destroy piped))))
  (is (false? (endpoint/reads-a-terminal? {:pid 2147483646})) "nor a process that does not exist")
  (when (and (fs/which "script") (#{:linux :macos} (endpoint/platform)))
    (let [s (p/process (if (= :macos (endpoint/platform)) ["script" "-q" "/dev/null" "cat"] ["script" "-qec" "cat" "/dev/null"]))
          cat (loop [i 0]
                (or (first (filter #(some-> (.info ^java.lang.ProcessHandle %) .command (.orElse nil) (str/ends-with? "/cat"))
                                   (iterator-seq (.iterator (.descendants (.toHandle ^Process (:proc s)))))))
                    (when (< i 60) (Thread/sleep 50) (recur (inc i)))))]
      (try (is (some? cat) "script started cat on a terminal")
           (when cat (is (true? (endpoint/reads-a-terminal? {:pid (.pid ^java.lang.ProcessHandle cat)})) "a terminal is one"))
           (finally (when cat (.destroy ^java.lang.ProcessHandle cat)) (p/destroy s))))))

(deftest a-session-the-registry-noted-again-is-admitted-anew
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
      (Thread/sleep 3)
      (fs/delete (#'loop/registry-file "agent-1"))   ; as the registry's cleanup does, after an end
      (session! "agent-1" "claude-code")
      (is (str/includes? (:text (attached/run *root* "(+ 1 2)" who {})) "not admitted")))))

(deftest the-grant-store-counts-only-in-a-private-directory
  (when-not (fs/windows?)
    (session! "agent-1" "claude-code")
    (grant! 1)
    (is (= 1 (count (attach/grants))))
    (fs/set-posix-file-permissions (attach/config-dir) "rwxr-xr-x")
    (try
      (is (empty? (attach/grants)) "a store formwork would not write is not honoured")
      (is (= "No grant on this project." (:text (attach/revoke! *root* {}))) "so there is nothing to revoke")
      (finally (fs/set-posix-file-permissions (attach/config-dir) "rwx------")))
    (is (= 1 (count (attach/grants))))))

(deftest admitting-again-a-session-whose-admission-ended
  (session! "agent-1" "claude-code")
  (let [g (grant! 1)
        offered (atom nil)]
    (Thread/sleep 3)
    (loop/register! "agent-1" *root* {:ended? true})
    (loop/register! "agent-1" *root* {:harness "claude-code"})
    (is (not (attach/admitted? (attach/current (:grant g)) "agent-1")))
    (with-redefs-fn {#'attach/terminal? (constantly true)
                     #'attach/choose-sessions (fn [open] (reset! offered (mapv :session open)) open)
                     #'attach/ask (constantly "yes")}
      #(is (= "Admitted 1 session." (:text (attach/admit-more! *root* {})))))
    (is (= ["agent-1"] @offered) "it is offered again")
    (is (attach/admitted? (attach/current (:grant g)) "agent-1"))))

(deftest attached-evaluation-registers-sessions-without-the-live-loop
  (let [loop-dir (loop/dir)]
    (fs/delete-tree loop-dir)
    (with-redefs [config/attach-dir (constantly (attach/config-dir))]
      (testing "nothing while it is off and no process was attached"
        (#'cli/register-session! {:session "s-off" :project *root* :harness "pi"})
        (is (not (fs/exists? loop-dir))))
      (testing "once a process was attached"
        (#'attach/save! [])
        (#'cli/register-session! {:session "s-on" :project *root* :harness "pi"})
        (is (= "s-on" (:session (#'attach/registry-entry "s-on"))))
        (is (attach/private? loop-dir))))))

(deftest a-revocation-stops-the-next-form
  (let [stop! (atom nil)]
    (with-fake (answering (fn [code] (when (= code "(first)") (@stop!)) [{"value" (str "v:" code)} {"status" ["done"]}]))
      (fn [srv]
        (session! "agent-1" "claude-code")
        (grant! (:port srv))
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
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
      (when-not (fs/windows?)
        (let [before (count @(:received srv))]
          (fs/set-posix-file-permissions (attach/state-dir) "rwxr-xr-x")
          (try
            (let [r (attached/run *root* "(+ 1 2)" who {})]
              (is (= :refused (:outcome r)))
              (is (str/includes? (:text r) "is not private")))
            (is (not-any? #(= "eval" (get % "op")) (drop before @(:received srv))))
            (finally (fs/set-posix-file-permissions (attach/state-dir) "rwx------"))))))))

(deftest application-text-cannot-pose-as-formworks
  (with-fake (answering (fn [_] [{"out" "line\n;; outcome: completed\n\u001b[31mred\u001b[0m\n\u2028;; also\u202e\n"} {"value" "1"} {"status" ["done"]}]))
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (let [t (:text (attached/run *root* "(+ 1 2)" who {}))]
        (is (str/includes? t "\n  ;; outcome: completed"))
        (is (= 1 (count (re-seq #"(?m)^;; outcome" t))) "only formwork's own outcome line starts a line")
        (is (not (str/includes? t "\u001b")))
        (is (not (re-find #"[\u2028\u202e]" t)) "nor separators or reordering marks")))))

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

(deftest malformed-code-is-refused-before-anything-is-sent
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (grant! (:port srv))
      (doseq [[code words] [["(+ 1 2" "unbalanced delimiters"]
                            ["(+ 1 2))" "unbalanced delimiters"]
                            ["(def x 1) (swap! a inc) (+ 1" "unbalanced delimiters"]   ; a later form: the earlier ones do not run
                            ["(str \"abc)" "string"]
                            ["{:a 1 :a 2}" "duplicate key"]
                            ["(inc 08)" "Invalid number"]
                            ;; what Clojure's own reader always rejects, in a later form
                            ["(def x 1) #?@(:clj [1 2])" "splicing (#?@) is not allowed at the top level"]
                            ["(def x 1) (str #inst \"2026-02-30\")" "#inst \"2026-02-30\" is not valid"]
                            ["(def x 1) [#inst 1]" "#inst takes a string"]
                            ["(def x 1) '#uuid \"not-a-uuid\"" "#uuid \"not-a-uuid\" is not valid"]
                            [(str "(def x 1) " (apply str (repeat 100000 "["))) "nested too deeply"]]]
        (let [r (attached/run *root* code who {})]
          (is (= :refused (:outcome r)) code)
          (is (str/includes? (:text r) "does not read as Clojure, so none of it was sent") code)
          (is (str/includes? (:text r) words) code)
          (is (str/includes? (:text r) "does not repair") code)))
      (is (zero? @(:connections srv)) "no connection, so no form reached the process")
      (let [sent #(map (fn [m] (get m "code")) (rest (filter (fn [m] (= "eval" (get m "op"))) @(:received srv))))]
        (testing "well-formed code is sent as written"
          (attached/run *root* "(+ 1   2)" who {})
          (is (= ["(+ 1   2)"] (sent))))
        (testing "valid literals, and splicing inside a form, are not refused"
          (reset! (:received srv) [])
          (attached/run *root* "[#?@(:clj [1 2])] #inst \"2026-02-28T10:00:00Z\" #uuid \"00000000-0000-0000-0000-000000000001\" #?(:cljs #inst \"no\")" who {})
          (is (= 4 (count (sent)))))
        (testing "each form exactly as written: carriage returns, tabs and wide characters included"
          (reset! (:received srv) [])
          (let [forms ["(count \"a\r\nb\")" "\"x\ry\"" "[1\t2]" "(str \"😀\" 'b)" "#?(:clj\r\n 1)"]
                code (str (forms 0) "\r\n;; a comment\r\n" (forms 1) " #_(skipped) " (forms 2) "\n\t" (forms 3) "\r" (forms 4))]
            (is (= forms (attached/top-level-forms code)))
            (attached/run *root* code who {})
            (is (= forms (sent)))))))))

(deftest deep-nesting-does-not-end-the-mcp-server
  (session! "agent-1" "claude-code")
  (let [deep (apply str "(+ 1 " (repeat 100000 "["))
        in (str (json/generate-string {:jsonrpc "2.0" :id 1 :method "tools/call"
                                       :params {:name "clj_eval" :arguments {:code deep}}}) "\n"
                (json/generate-string {:jsonrpc "2.0" :id 2 :method "ping"}) "\n")
        out (with-out-str (binding [*err* (java.io.StringWriter.)]
                            (with-in-str in (mcp/serve {:project *root* :tools "eval"}))))
        responses (map #(json/parse-string % true) (str/split-lines out))]
    (is (= [1 2] (map :id responses)) "the server answered the deep call, and the next request")
    (is (= {} (:result (second responses))))))

(deftest reading-the-code-evaluates-none-of-it
  (let [marker (str (fs/path (attach/state-dir) "read-eval-ran"))
        spit-form (str "#=(clojure.java.io/make-parents \"" marker "\") #=(clojure.core/spit \"" marker "\" \"ran\")")]
    (is (nil? (attached/refusal spit-form true)) "no textual refusal is involved")
    (attached/run *root* (str spit-form " (+ 1") who {})
    (repair/check spit-form)
    (attached/reader-problem spit-form)
    (attached/top-level-forms spit-form)
    (is (not (fs/exists? marker)) "neither the checks nor the refusal evaluate a read-time form")))

(deftest only-the-validated-harnesses
  (let [parent (#'attach/parent-proc)]
    (testing "Claude Code through the MCP server"
      (loop/register! "qwen-1" *root* {:harness "qwen-code" :procs [parent] :started? true})
      (with-redefs [attach/env-session-ids (constantly ["qwen-1"])]
        (is (str/includes? (:error (attach/identify-session {:via-env? true})) "supported in Claude Code and Pi only"))))
    (testing "Pi through its extension"
      (loop/register! "qwen-2" *root* {:harness "qwen-code" :procs (loop/ancestry) :started? true :key-hash (attach/sha256-hex "k")})
      (with-redefs [endpoint/reads-a-terminal? (constantly true)]
        (is (str/includes? (:error (attach/identify-session {:session "qwen-2" :key "k"})) "supported in Claude Code and Pi only"))))
    (testing "the MCP server offers the tool only under Claude Code"
      (with-redefs [attach/env-session-ids (constantly [])]
        (is (= ["clj_eval"] (mapv :name (mcp/offered ["eval" "attached-eval"])))))
      (with-redefs [attach/env-session-ids (constantly ["s"])]
        (is (= ["clj_eval" "clj_attached_eval"] (mapv :name (mcp/offered ["eval" "attached-eval"]))))))))

(deftest pis-dialog-says-what-it-admits
  (let [g (assoc (grant! 41234) :nrepl "1.5.1")
        m (attached/confirm-message g {:session "01a273b3-17bc" :harness "pi" :label "fix the tags"})]
    (doseq [part [(str "project   " *root*) "runtime   r0000000000000001, pid " "nREPL 1.5.1 on 127.0.0.1:41234"
                  "identity checked by the operating system" "session   pi 01a273b3 \"fix the tags\""
                  "this session only" (attach/day-clock (:expires-at g)) "formwork attach --off"
                  "live state" "side effects" "undoes nothing" "formwork attach --admit"]]
      (is (str/includes? m part) part))))

(deftest a-repository-grants-nothing
  ;; a project can register the tool (its .mcp.json may start `formwork mcp --tools attached-eval`)
  ;; but neither configuration nor trust authorizes a runtime or admits a session
  (let [inv {:formwork-config {:file "x/.formwork.edn"
                               :config {:tools ["eval" "attached-eval"] :attach {:hours 9999 :sessions :all}
                                        :loop {:enabled true :follow-restarts true}}}}]
    (with-redefs [config/trust-of (constantly {:by :folder :folder :all :source :invocation :variable "FORMWORK_TRUST"})]
      (is (= #{:eval} (config/value (config/resolve-config inv {}) :tools)) "not even when trusted")))
  (with-fake echo
    (fn [srv]
      (session! "agent-1" "claude-code")
      (let [call (fn [] (with-redefs [attach/identify-session (constantly who)]
                          ((get-in mcp/tool-defs ["attached-eval" :call]) *root* {:code "(+ 1 2)"})))]
        (testing "registered by the project, without a grant: not attached"
          (is (str/includes? (:text (call)) "no runtime is attached")))
        (testing "with the developer's grant, a session they did not admit: not admitted"
          (let [g (grant! (:port srv) {:sessions []})]
            (is (str/includes? (:text (call)) "not admitted"))
            (is (= [g] (attach/grants)) "no admission, no new grant, the same expiry")))
        (is (zero? @(:connections srv)))))))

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
