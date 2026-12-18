(ns formwork.attach-integration-test
  "Attached evaluation against real nREPL servers in separate processes: Babashka's (always), and
   JVM nREPL 1.5.1 with cider-nrepl 0.58.0 and nREPL 1.8.0 when the Clojure CLI is on the PATH.
   The servers' sockets belong to their own processes, so the identity checks are the real ones."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [formwork.attach :as attach]
            [formwork.attached :as attached]
            [formwork.endpoint :as endpoint]
            [formwork.loop :as loop]
            [formwork.nrepl :as n]
            [formwork.state :as state]
            [formwork.support :as support]))

(def ^:dynamic *root* nil)
(def ^:dynamic *dirs* nil)

(defn- private-dir! [d]
  (fs/create-dirs d)
  (when-not (fs/windows?) (fs/set-posix-file-permissions d "rwx------"))
  (str d))

(defn- with-dirs [t]
  (let [tmp (fs/create-temp-dir {:prefix "formwork-attach-it-"})
        st (private-dir! (fs/path tmp "state"))
        cfg (private-dir! (fs/path tmp "config"))
        proj (str (fs/canonicalize (doto (fs/path tmp "proj") fs/create-dirs)))]
    (private-dir! (fs/path st "loop"))
    (spit (str (fs/path proj "bb.edn")) "{:paths [\"src\"]}\n")
    (try
      (with-redefs [state/base-dir (constantly st) attach/config-dir (constantly (str (fs/path cfg "formwork")))]
        (binding [*root* proj *dirs* {:state st :config cfg :tmp (str tmp)}
                  support/*dirs* {:root (str tmp)}]
          (t)))
      (finally (fs/delete-tree tmp)))))

(use-fixtures :each with-dirs)

(defn- port-file [] (str (fs/path *root* ".nrepl-port")))

(defn- await-port [proc]
  (loop [i 0]
    (cond
      (and (fs/exists? (port-file)) (re-matches #"\d+" (str/trim (slurp (port-file)))))
      (parse-long (str/trim (slurp (port-file))))
      (or (> i 600) (not (.isAlive ^Process (:proc proc)))) (throw (ex-info "the server did not start" {}))
      :else (do (Thread/sleep 100) (recur (inc i))))))

(defn- start-bb! [& [port]]
  (fs/delete-if-exists (port-file))
  ;; bb nrepl-server writes no port file: a tiny launcher does, as projects' own scripts do
  (let [script (str (fs/path (:tmp *dirs*) "serve.clj"))]
    (spit script (str "(require '[babashka.nrepl.server :as srv])"
                      "(let [s (srv/start-server! {:host \"127.0.0.1\" :port " (or port 0) " :quiet true})]"
                      " (spit \".nrepl-port\" (str (.getLocalPort ^java.net.ServerSocket (:socket s)))) @(promise))"))
    (let [proc (p/process {:dir *root* :out :discard :err :discard :env (support/env)} "bb" script)]
      {:proc proc :port (await-port proc) :pid (.pid ^Process (:proc proc))})))

(defn- start-jvm! [nrepl-version cider?]
  (fs/delete-if-exists (port-file))
  (let [deps (str "{:deps {nrepl/nrepl {:mvn/version \"" nrepl-version "\"}"
                  (when cider? " cider/cider-nrepl {:mvn/version \"0.58.0\"}") "}}")
        proc (p/process {:dir *root* :out :discard :err :discard :env (support/env {:java? true})}
                        "clojure" "-Sdeps" deps "-M" "-m" "nrepl.cmdline"
                        (if cider? "--middleware" "--bind") (if cider? "[cider.nrepl/cider-middleware]" "127.0.0.1"))]
    {:proc proc :port (await-port proc) :pid (.pid ^Process (:proc proc))}))

(defn- stop! [srv] (p/destroy-tree (:proc srv)) (deref (:proc srv) 5000 nil))

(defn- grant! [srv sessions]
  (let [t (System/currentTimeMillis)]
    (#'attach/save! [{:grant "gtest0001" :root *root* :runtime "r0000000000000002"
                      :pid (:pid srv) :process-start (endpoint/start-of (:pid srv))
                      :port (:port srv) :platform (endpoint/platform) :interrupt? true
                      :granted-at t :expires-at (+ t 3600000) :mechanism :terminal
                      :sessions (into {} (for [s sessions] [s {:admitted-at t :via :terminal}]))}])))

(def ^:private who {:session "agent-1" :harness "claude-code"})

(defn- developer
  "A client of the developer's own: a session with a var, an atom and a namespace of its own."
  [port]
  (let [c (n/connect "127.0.0.1" port {})
        s (n/clone! c (+ (n/now-ms) 5000))
        ev (fn [code & [ms]] (n/evaluate! c {:sid s :code code :deadline (+ (n/now-ms) (or ms 10000))}))]
    {:conn c :session s :eval ev}))

(defn- exercise
  "The checks every real server gets."
  [srv label]
  (testing label
    (loop/register! "agent-1" *root* {:harness "claude-code"})
    (grant! srv ["agent-1"])
    (testing "identity: the listening socket is the server's, and not this process's"
      (is (:ok? (endpoint/listener (:pid srv) (:port srv))))
      ;; Linux sees who holds it; macOS's targeted lsof only that this process does not
      (is (#{:another-process :not-held} (:reason (endpoint/listener (.pid (java.lang.ProcessHandle/current)) (:port srv))))))
    (let [g (first (attach/grants))
          median (fn [f] (let [ts (sort (for [_ (range 7)] (let [t (System/nanoTime)] (f) (/ (- (System/nanoTime) t) 1e6))))]
                           (format "%.1f" (nth ts 3))))]
      (println (str "measured: " label " on " (name (endpoint/platform)) ": identity check (listener) "
                    (median #(attach/verify g)) " ms, attached evaluation of (+ 1 2) "
                    (median #(attached/run *root* "(+ 1 2)" who {})) " ms (medians of 7)")))
    (let [dev (developer (:port srv))
          before-file (fs/read-all-bytes (port-file))]
      (try
        ((:eval dev) "(do (in-ns 'dev.state) (clojure.core/refer-clojure) (def counter (atom 41)) (def answer 42) :ready)")
        (let [sessions-before (n/ls-sessions (:conn dev) (+ (n/now-ms) 5000))
              slow (future ((:eval dev) "(do (Thread/sleep 1500) (swap! dev.state/counter inc))"))
              _ (Thread/sleep 200)
              r (attached/run *root* "(+ 1 2) (def mine 7) [@dev.state/counter dev.state/answer]" who {})]
          (testing "an evaluation completes, alongside the developer's"
            (is (= :completed (:outcome r)) (:text r))
            (is (str/includes? (:text r) "=> 3"))
            (is (str/includes? (:text r) "=> [41 42]")))
          (testing "the developer's evaluation was not interrupted"
            (let [d (deref slow 10000 :hung)]
              (is (= :completed (:outcome d)))
              (is (= ["42"] (:values d)))))
          (testing "the developer's state and sessions are as they were"
            (is (= ["\"dev.state\""] (:values ((:eval dev) "(str *ns*)"))))
            (is (= ["[42 42]"] (:values ((:eval dev) "[@counter answer]"))))
            (is (= sessions-before (n/ls-sessions (:conn dev) (+ (n/now-ms) 5000))) "formwork's session is gone, the others stay")
            (is (= (seq before-file) (seq (fs/read-all-bytes (port-file)))) "the port file is untouched")
            (is (= [(pr-str [(attached/scratch-ns "agent-1")])]
                   (:values ((:eval dev) "(vec (sort (filter #(clojure.string/starts-with? % \"formwork\") (map str (all-ns)))))")))
                "no formwork namespace besides the scratch one"))
          (testing "var and namespace changes: refused on the developer's namespace, accepted on the agent's own (0.5.1)"
            (let [r (attached/run *root* "(ns-unmap 'dev.state 'answer)" who {})]
              (is (= :refused (:outcome r)) (:text r))
              (is (= ["42"] (:values ((:eval dev) "dev.state/answer"))) "the developer's var is still there"))
            (let [r (attached/run *root* "(def probe 1) (alter-var-root #'probe inc) (intern *ns* 'b1 2) [probe b1]" who {})]
              (is (= :completed (:outcome r)) (:text r))
              (is (str/includes? (:text r) "=> [2 2]")))
            (let [r (attached/run *root* (str "(ns-unmap '" (attached/scratch-ns "agent-1") " 'b1) (resolve 'b1)") who {})]
              (is (= :completed (:outcome r)) (:text r))
              (is (str/includes? (:text r) "=> nil"))))
          (testing "a busy loop: interrupted or unconfirmed, the process left alone, the next call refused"
            (let [r (attached/run *root* "(loop [i 0] (recur (inc i)))" who {:timeout 1})]
              (is (#{:interrupted :unconfirmed} (:outcome r)) (:text r))
              (is (endpoint/alive? (:pid srv)))
              (is (str/includes? (:text (attached/run *root* "(+ 1 1)" who {})) "may still be running")))))
        (finally (n/close! (:conn dev)))))))

(deftest babashka-nrepl-server
  (let [srv (start-bb!)]
    (try (exercise srv "bb nrepl-server")
         (finally (stop! srv)))))

(deftest jvm-nrepl-servers
  (if-not (fs/which "clojure")
    (println "skipped: jvm-nrepl-servers (no Clojure CLI on the PATH)")
    (doseq [[v cider?] [["1.5.1" true] ["1.8.0" false]]]
      (let [srv (start-jvm! v cider?)]
        (try (exercise srv (str "nREPL " v (when cider? " with cider-nrepl")))
             (finally (stop! srv)))))))

(deftest a-restart-on-the-same-port-withdraws-the-grant
  (let [a (start-bb!)]
    (loop/register! "agent-1" *root* {:harness "claude-code"})
    (grant! a ["agent-1"])
    (is (= :completed (:outcome (attached/run *root* "(+ 1 2)" who {}))))
    (stop! a)
    (let [b (start-bb! (:port a))]
      (try
        (is (= (:port a) (:port b)))
        (let [r (attached/run *root* "(+ 1 2)" who {})]
          (is (= :refused (:outcome r)))
          (is (str/includes? (:text r) "The grant is withdrawn")))
        (is (empty? (attach/grants)))
        (finally (stop! b))))))

(deftest an-mcp-server-identifies-its-session
  ;; this test process plays the harness: it runs formwork's SessionStart hook through `sh -c`
  ;; (as Claude Code does) and starts `formwork mcp` with the session id in its environment
  (let [srv (start-bb!)
        env (support/env {:extra {"FORMWORK_STATE_DIR" (:state *dirs*) "XDG_CONFIG_HOME" (:config *dirs*)}})
        hook! (fn [sid] @(p/process {:dir *root* :in (json/generate-string {:hook_event_name "SessionStart" :cwd *root* :session_id sid})
                                     :out :string :err :string :env env}
                                    "sh" "-c" (str support/launcher " hook --harness claude-code")))
        call (fn [sid & [later]]
               (hook! sid)
               (let [mcp (p/process {:dir *root* :err :string :env (assoc env "CLAUDE_CODE_SESSION_ID" sid)}
                                    support/launcher "mcp" "--tools" "attached-eval")
                     w (java.io.PrintWriter. ^java.io.OutputStream (:in mcp) true)
                     rd (java.io.BufferedReader. (java.io.InputStreamReader. ^java.io.InputStream (:out mcp)))
                     send (fn [m] (.println w (json/generate-string m)) (json/parse-string (.readLine rd) true))]
                 (send {:jsonrpc "2.0" :id 1 :method "initialize" :params {:protocolVersion "2025-06-18"}})
                 (when later (hook! later))
                 (let [r (send {:jsonrpc "2.0" :id 2 :method "tools/call" :params {:name "clj_attached_eval" :arguments {:code "(* 6 7)"}}})]
                   (.close w) (deref mcp 10000 nil)
                   (get-in r [:result :content 0 :text]))))]
    (try
      (hook! "agent-1")              ; the developer admits a session that has started
      (grant! srv ["agent-1"])
      (is (str/includes? (call "agent-1") "=> 42"))
      (is (str/includes? (call "agent-2") "not admitted"))
      (is (str/includes? (call "agent-1" "agent-3") "earlier session") "after /clear the server's id is refused")
      (finally (stop! srv)))))

;; ------------------------------------------------------------------ the research plan's four arms

(def ^:private report-src (str (fs/absolutize "report/src")))
(def ^:private watcher-script (str (fs/absolutize "test/loop/watcher.clj")))

(defn- start-reporting-bb!
  "A process that reports through formwork-report (the stand-in watcher, which loads each
   changed file) and serves nREPL, as an adapted project does."
  [env]
  (fs/delete-if-exists (port-file))
  (let [script (str (fs/path (:tmp *dirs*) "serve-and-watch.clj"))]
    (spit script (str "(require '[babashka.nrepl.server :as srv])"
                      "(let [s (srv/start-server! {:host \"127.0.0.1\" :port 0 :quiet true})]"
                      " (spit \".nrepl-port\" (str (.getLocalPort ^java.net.ServerSocket (:socket s)))))"
                      "(load-file " (pr-str watcher-script) ")"))
    (let [proc (p/process {:dir *root* :out :discard :err :discard :env env}
                          "bb" "-cp" (str "src:" report-src) script)]
      {:proc proc :port (await-port proc) :pid (.pid ^Process (:proc proc))})))

(deftest the-four-arms-of-the-research-plan
  ;; docs/loop-research-plan.md: A (attach off, loader reports off), B (off, on), C (on, off),
  ;; D (on, on). The application reports and serves nREPL in every arm; the arms may differ only
  ;; in the tool list, the loader's note after an edit, and the evaluation label's load line.
  (let [core (str (fs/path *root* "src" "arm" "core.clj"))
        _ (do (fs/create-dirs (fs/parent core)) (spit core "(ns arm.core)\n\n(defn f [] 0)\n"))
        base (support/env {:extra {"FORMWORK_STATE_DIR" (:state *dirs*) "XDG_CONFIG_HOME" (:config *dirs*)}})
        srv (start-reporting-bb! base)]
    (try
      ;; the developer attaches the process (before the agent sessions start)
      (let [c (loop [i 0]
                (let [c (first (remove :error (attach/candidates *root* {})))]
                  (if (or c (> i 100)) c (do (Thread/sleep 100) (recur (inc i))))))
            h (:runtime c) t (System/currentTimeMillis)]
        (is (some? c) "the reporting process is attachable")
        (#'attach/save! [{:grant "garms0001" :root (:root h) :runtime (:runtime h) :pid (:pid h)
                          :process-start (:process-start h) :port (:port c) :port-file (:port-file c)
                          :platform (endpoint/platform) :nrepl "bb" :interrupt? true :granted-at t
                          :expires-at (+ t 3600000) :mechanism :terminal :sessions {}}]))
      (let [results
            (into {}
                  (for [[arm loop? attached?] [["A" false false] ["B" true false] ["C" false true] ["D" true true]]
                        :let [sid (str "arm-" arm)
                              env (assoc base "FORMWORK_LOOP" (if loop? "on" "off"))
                              hook! (fn [ev]
                                      (let [r @(p/process {:dir *root* :in (json/generate-string (merge {:cwd *root* :session_id sid} ev))
                                                           :out :string :err :string :env env}
                                                          "sh" "-c" (str support/launcher " hook --harness claude-code"))]
                                        (when (str/starts-with? (:out r) "{")
                                          (get-in (json/parse-string (:out r) true) [:hookSpecificOutput :additionalContext]))))
                              _ (hook! {:hook_event_name "SessionStart"})
                              _ (when attached? (attach/admit! "garms0001" sid :terminal {:harness "claude-code"}))
                              mcp (p/process {:dir *root* :err :string :env (assoc env "CLAUDE_CODE_SESSION_ID" sid)}
                                             support/launcher "mcp" "--tools" (if attached? "eval,attached-eval" "eval"))
                              w (java.io.PrintWriter. ^java.io.OutputStream (:in mcp) true)
                              rd (java.io.BufferedReader. (java.io.InputStreamReader. ^java.io.InputStream (:out mcp)))
                              send (fn [m] (.println w (json/generate-string m)) (json/parse-string (.readLine rd) true))
                              _ (send {:jsonrpc "2.0" :id 1 :method "initialize" :params {:protocolVersion "2025-06-18"}})
                              tools (mapv :name (get-in (send {:jsonrpc "2.0" :id 2 :method "tools/list"}) [:result :tools]))
                              ;; the agent's edit, which the project's watcher loads in every arm
                              _ (spit core (str "(ns arm.core)\n\n(defn f [] " (count arm) (int (first arm)) ")\n"))
                              note (hook! {:hook_event_name "PostToolUse" :tool_name "Edit" :tool_input {:file_path core}})
                              label (when attached?
                                      (get-in (send {:jsonrpc "2.0" :id 3 :method "tools/call"
                                                     :params {:name "clj_attached_eval" :arguments {:code "(arm.core/f)"}}})
                                              [:result :content 0 :text]))]]
                    (do (.close w) (deref mcp 10000 nil)
                        [arm {:tools tools :note note :label label :value (str "=> 1" (int (first arm)))}])))
            {:strs [A B C D]} results
            loaded "loaded src/arm/core.clj as you left it"]
        (testing "the tool list: attached evaluation added in C and D, nothing else"
          (is (= ["clj_eval"] (:tools A) (:tools B)))
          (is (= ["clj_eval" "clj_attached_eval"] (:tools C) (:tools D))))
        (testing "the loader's note after an edit: in B and D only"
          (is (not (str/includes? (str (:note A)) "loaded")) (:note A))
          (is (not (str/includes? (str (:note C)) "loaded")) (:note C))
          (is (str/includes? (str (:note B)) loaded) (:note B))
          (is (str/includes? (str (:note D)) loaded) (:note D))
          (is (= (:note A) (:note C)) "A and C hear the same after an edit")
          (is (= (:note B) (:note D)) "B and D hear the same after an edit"))
        (testing "attached evaluation in C and D sees the loaded edit; only D's label names the load"
          (is (str/includes? (str (:label C)) (:value C)) (:label C))
          (is (str/includes? (str (:label D)) (:value D)) (:label D))
          (is (not (str/includes? (str (:label C)) "after its load")) (:label C))
          (is (str/includes? (str (:label D)) "after its load of src/arm/core.clj (your edit") (:label D))))
      (finally (stop! srv)))))
