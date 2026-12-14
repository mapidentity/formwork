(ns formwork.attach
  "Grants to evaluate in a developer's running process, and the admission of agent sessions to
   them (docs/nrepl-design.md R0: D2, D3, D4, D5, D6, D12, D16; docs/attach.md).

   A *grant* is the developer's decision, made in a terminal with `formwork attach`, that agents
   may evaluate code in one running process of the project: the process that reports through
   formwork-report and holds the nREPL endpoint. It names that process (pid and start time), the
   endpoint, when it was made and when it ends (at most 7 days). Nothing else grants: not a
   repository's configuration, not `formwork trust`, not a port file, not a runtime's report,
   not an agent's tool call.

   *Admission* says which agent sessions may use a grant: the sessions the developer chose in
   the terminal (from the session registry), or, in Pi, the session whose user confirmed in
   Pi's own dialog. No session is admitted by default, and none in the future. A session's
   admission ends with the session, and with the grant.

   A grant ends when it expires, when it is revoked (`formwork attach --off`), and when the
   process it names is no longer the one that serves the endpoint (a restart, a reused pid, a
   port taken over). Nothing renews it.

   The terminal is a safeguard against accidents, not proof that a person answered: a process
   with the user's privileges can write this file or drive a terminal itself."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [formwork.config :as config]
            [formwork.endpoint :as endpoint]
            [formwork.loop :as loop]
            [formwork.nrepl :as nrepl]
            [formwork.state :as state])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.time Instant ZoneId]
           [java.time.format DateTimeFormatter]))

(def max-hours (* 7 24))
(def default-hours 24)

;; ------------------------------------------------------------------ files

(defn config-dir [] (config/attach-dir))

(defn grants-file [] (str (fs/path (config-dir) "attach.edn")))

(defn state-dir [] (str (fs/path (state/base-dir) "attach")))

(def ^:private posix? (delay (contains? (set (.supportedFileAttributeViews (java.nio.file.FileSystems/getDefault))) "posix")))

(defn private?
  "A file or directory of this user that no one else can read or write."
  [f]
  (try
    (and (fs/exists? f {:nofollow-links true})
         (not (fs/sym-link? f))
         (or (not @posix?)
             (let [perms (str (PosixFilePermissions/toString (Files/getPosixFilePermissions (fs/path f) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))))]
               (and (= (str (fs/owner f {:nofollow-links true})) (System/getProperty "user.name"))
                    (= "------" (subs perms 3))))))
    (catch Exception _ false)))

(defn- mkdir-private! [d]
  (when-not (fs/exists? d)
    (fs/create-dirs (fs/parent d))
    (try (Files/createDirectory (fs/path d) (into-array FileAttribute
                                                        (if @posix? [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rwx------"))] [])))
         (catch java.nio.file.FileAlreadyExistsException _ nil)))
  (private? d))

(defn write-private!
  "Writes `text` to `target` (0600) through a temporary file and an atomic rename; false when the
   directory is not private."
  [target text]
  (when (mkdir-private! (str (fs/parent target)))
    (let [tmp (fs/path (fs/parent target) (str "." (fs/file-name target) "." (System/nanoTime) ".tmp"))]
      (try
        (Files/createFile tmp (into-array FileAttribute
                                          (if @posix? [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))] [])))
        (spit (str tmp) text)
        (fs/move tmp target {:replace-existing true :atomic-move true})
        true
        (finally (fs/delete-if-exists tmp))))))

(defn with-file-lock
  "Calls `f` holding an exclusive lock on `file` (created 0600 in place, never renamed over, in a
   private directory), waiting at most `wait-ms`: {:value (f)}, or nil when the lock was not had
   or the file is not private. The lock ends when its channel closes, also when this process dies."
  [file wait-ms f]
  (when (mkdir-private! (str (fs/parent file)))
    (let [p (fs/path file)
          ch (try (java.nio.channels.FileChannel/open
                   p (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                          java.nio.file.StandardOpenOption/WRITE
                                                          LinkOption/NOFOLLOW_LINKS]))
                  (catch Exception _ nil))]
      (when ch
        (try
          (when @posix?
            (try (Files/setPosixFilePermissions p (PosixFilePermissions/fromString "rw-------")) (catch Exception _ nil)))
          (when (private? file)
            (let [until (+ (System/currentTimeMillis) wait-ms)
                  lk (loop []
                       (or (try (.tryLock ch) (catch Exception _ nil))
                           (when (< (System/currentTimeMillis) until) (Thread/sleep 50) (recur))))]
              (when lk {:value (f)})))
          (finally (.close ch)))))))

(defn clean
  "Text from the application, the server or a report, for showing: control characters (terminal
   escapes), Unicode's line and paragraph separators and the characters that reorder or hide text
   (bidirectional controls, zero-width marks) removed; with `one-line?`, line breaks and tabs
   become spaces."
  ([s] (clean s false))
  ([s one-line?]
   (let [t (str/replace (str s) #"[\x00-\x08\x0b-\x1f\x7f\x{80}-\x{9f}\x{061c}\x{200b}-\x{200f}\x{2028}-\x{202e}\x{2060}-\x{2069}\x{feff}]" "")]
     (if one-line? (str/replace t #"[\n\t]" " ") t))))

(defn read-private [f]
  (when (and (private? f) (< (fs/size f) (* 1024 1024)))
    (try (edn/read-string (slurp f)) (catch Exception _ nil))))

(defn- now [] (System/currentTimeMillis))

(defn hex [n] (apply str (repeatedly n #(format "%x" (rand-int 16)))))

(defn sha1-hex [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-1") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn sha256-hex [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn clock
  "HH:mm:ss of a millisecond time (or an ISO instant string), local time."
  [t]
  (try (.format (DateTimeFormatter/ofPattern "HH:mm:ss")
                (.atZone (if (string? t) (Instant/parse t) (Instant/ofEpochMilli (long t))) (ZoneId/systemDefault)))
       (catch Exception _ (str t))))

(defn day-clock [ms]
  (.format (DateTimeFormatter/ofPattern "EEE d MMM HH:mm") (.atZone (Instant/ofEpochMilli (long ms)) (ZoneId/systemDefault))))

;; ------------------------------------------------------------------ the grant store

(defn grants
  "Every grant in the store, expired or not. Empty when the file or its directory is missing or
   not private: formwork writes the store only in a private directory, so it honours only that."
  []
  (let [m (when (private? (config-dir)) (read-private (grants-file)))]
    (if (and (map? m) (= 1 (:v m)) (vector? (:grants m)))
      (filterv #(and (map? %) (string? (:grant %)) (integer? (:pid %)) (string? (:process-start %))
                     (integer? (:port %)) (string? (:root %)) (integer? (:expires-at %)))
               (:grants m))
      [])))

(defn- save! [gs]
  (write-private! (grants-file) (pr-str {:v 1 :grants (vec gs)})))

(defn- update-grants!
  "Changes the store under its lock; truthy when the change was written."
  [f]
  (:value (with-file-lock (str (grants-file) ".lock") 5000 #(save! (f (grants))))))

(defn runtime-key
  "A name for one process (pid and start time), for the files kept about it."
  [{:keys [pid process-start]}]
  (subs (sha1-hex (str pid " " process-start)) 0 12))

(defn expired? [g] (>= (now) (:expires-at g)))

(defn current
  "Grant `id` as the store holds it now, when it exists and has not expired."
  [id]
  (first (filter #(and (= id (:grant %)) (not (expired? %))) (grants))))

(defn related-grants
  "The unexpired grants whose project and `root` are related (the same directory, or one
   inside the other)."
  [root]
  (let [c (loop/canonical root)]
    (filterv #(and (not (expired? %))
                   (let [r (:root %)] (and c (or (= c r) (fs/starts-with? c r) (fs/starts-with? r c)))))
             (grants))))

(defn withdraw!
  "Removes grant `id` (an identity change or a revocation)."
  [id]
  (update-grants! (fn [gs] (remove #(= id (:grant %)) gs))))

(defn admit!
  "Admits session `sid` to grant `id`, noting how."
  [id sid via {:keys [harness label]}]
  (update-grants! (fn [gs] (mapv #(if (= id (:grant %))
                                    (assoc-in % [:sessions sid] (cond-> {:admitted-at (now) :via via}
                                                                  harness (assoc :harness harness)
                                                                  label (assoc :label label)))
                                    %)
                                 gs))))

;; ------------------------------------------------------------------ the agent session

(defn- registry-entry [sid] (first (filter #(= sid (:session %)) (loop/registered))))

(defn admitted?
  "Is session `sid` admitted to grant `g` now? The session must be in the registry and not have
   ended since it was admitted: an end ends the admission, also when the session resumes later."
  [g sid]
  (let [a (get-in g [:sessions sid]) e (registry-entry sid)]
    (boolean (and (map? a) e (not (integer? (:ended-at e)))
                  (> (long (or (:admitted-at a) 0)) (long (or (:last-ended-at e) 0)))
                  ;; a session the registry forgot and noted again (after its end, or a long idle
                  ;; time) is a new one: an admission from before does not hold
                  (>= (long (or (:admitted-at a) 0)) (long (or (:started-at e) Long/MAX_VALUE)))))))

(defn- parent-proc []
  (try (let [ph (.orElse (.parent (java.lang.ProcessHandle/current)) nil)]
         (when ph {:pid (.pid ph) :start (some-> (.startInstant (.info ph)) (.orElse nil) str)}))
       (catch Exception _ nil)))

(def supported-harnesses
  "The harnesses attached evaluation is validated with, and how each calls it: Claude Code
   through formwork's MCP server, Pi through formwork's extension. Others (Qwen Code among them:
   it passes its session id as Claude Code does, which alone does not establish that the
   authorization behaves as it should) are refused."
  {"claude-code" :mcp "pi" :extension})

(defn env-session-ids
  "The session id Claude Code put in this MCP server's environment."
  []
  (keep #(some-> (System/getenv %) str/trim not-empty) ["CLAUDE_CODE_SESSION_ID"]))

(defn- unsupported [harness]
  (str "attached evaluation is supported in Claude Code and Pi only"
       (when harness (str "; this session's harness is " (clean harness true)))))

(defn identify-session
  "The agent session calling, as far as it can be established:
     {:session sid :harness h :label l} or {:error text}.

   Pi passes its session id with each call (`--session`), from Pi's own session manager, so it is
   always the current one; and its process's secret (`key`), whose hash formwork's Pi extension
   registered with the session when it started (formwork.loop/register!). Session ids are no
   secret: without the key, a command an agent runs could pose as any session. An MCP server learns its session from the harness's environment at
   start (CLAUDE_CODE_SESSION_ID, QWEN_CODE_SESSION_ID), which stays the same after /clear or a
   session switch. So that id is used only when the session registry shows it belongs to the
   harness process that started this server (its parent, recorded by formwork's hooks) and is
   the latest session of that process; otherwise the call is refused."
  [{:keys [session key via-env?]}]
  (if-not via-env?
    (let [e (some-> session registry-entry)]
      (cond (nil? session) {:error "the agent session is unknown"}
            (nil? e) {:error (str "session " (subs session 0 (min 8 (count session))) " is not in formwork's session registry (formwork's hooks register it when the session starts)")}
            (not (and (string? key) (string? (:key-hash e))
                      (java.security.MessageDigest/isEqual (.getBytes (sha256-hex key) "UTF-8") (.getBytes ^String (:key-hash e) "UTF-8"))
                      ;; and called by the process that registered the key (Pi itself), not by
                      ;; something a command started
                      (= (parent-proc) (select-keys (:key-proc e) [:pid :start]))))
            {:error (str "this call does not come from the session's own Pi extension, or the session is open in a second Pi process"
                         " (`formwork attached-eval` serves formwork's Pi extension; agents use the clj_attached_eval tool)")}
            ;; Pi in a terminal: what an agent's command line runs reads no terminal, so it cannot
            ;; stand in for Pi (D2's bar: a process driving a terminal of its own still can)
            (not (endpoint/reads-a-terminal? (parent-proc)))
            {:error "Pi is not running in a terminal: attached evaluation serves interactive Pi sessions only"}
            (integer? (:ended-at e)) {:error "this agent session has ended"}
            (not= :extension (supported-harnesses (:harness e))) {:error (unsupported (:harness e))}
            :else {:session session :harness (:harness e) :label (:label e)}))
    (let [ids (env-session-ids)
          parent (parent-proc)
          regs (loop/registered)
          mine (fn [e] (some #(and (= (:pid parent) (:pid %)) (= (:start parent) (:start %))) (:procs e)))
          of-parent (filter mine regs)
          latest (last (sort-by #(or (:proc-since %) 0) of-parent))
          candidates (filter (fn [id] (some #(and (= id (:session %)) (mine %)) regs)) ids)]
      (cond
        (empty? ids) {:error (str "the harness did not tell this MCP server its session (CLAUDE_CODE_SESSION_ID): "
                                  (unsupported nil))}
        (or (nil? parent) (nil? (:start parent))) {:error "the harness process that started this MCP server cannot be identified"}
        (empty? candidates) {:error "the session this MCP server was started for is not registered by formwork's hooks for this harness process (are formwork's hooks installed?)"}
        (not= (:session latest) (first candidates))
        {:error "this MCP server was started for an earlier session of the harness (after /clear, /resume or a session switch it keeps the old one); reconnect formwork's MCP server (Claude Code: /mcp, then Reconnect)"}
        (integer? (:ended-at latest)) {:error "this agent session has ended"}
        (not= :mcp (supported-harnesses (:harness latest))) {:error (unsupported (:harness latest))}
        :else {:session (:session latest) :harness (:harness latest) :label (:label latest)}))))

;; ------------------------------------------------------------------ discovery and identity

(defn port-file-port
  "The port in `dir`/.nrepl-port, when the file passes the checks of docs/attach.md: a regular
   file (not a link), small, digits only, not tracked by git. {:port n :file f} or {:error text}."
  [dir]
  (let [f (str (fs/path dir ".nrepl-port"))]
    (cond
      (not (fs/exists? f {:nofollow-links true})) {:error (str "no .nrepl-port in " dir)}
      (fs/sym-link? f) {:error (str f " is a link")}
      (not (fs/regular-file? f)) {:error (str f " is not a regular file")}
      (> (fs/size f) 16) {:error (str f " is too large to be a port file")}
      (zero? (:exit (try (p/shell {:dir dir :out :discard :err :discard :continue true} "git" "ls-files" "--error-unmatch" ".nrepl-port")
                         (catch Exception _ {:exit 1}))))
      {:error (str f " is tracked by git: a port file in a repository is not trusted")}
      :else (let [s (str/trim (slurp f))
                  n (when (re-matches #"\d{1,5}" s) (parse-long s))]
              (if (and n (<= 1 n 65535)) {:port n :file f} {:error (str f " does not hold a port number")})))))

(defn verify
  "Is the process grant or candidate `g` ({:pid :process-start :port}) still the one serving its
   endpoint? {:ok? true :process {...}} or {:ok? false :reason text}. Uses the operating system
   only; it does not connect."
  [{:keys [pid process-start port]}]
  (let [start (endpoint/start-of pid)]
    (cond
      (not (endpoint/supported?)) {:ok? false :reason (str "attached evaluation is not available on " (System/getProperty "os.name"))}
      (not (endpoint/alive? pid)) {:ok? false :reason (str "process " pid " has ended")}
      (nil? start) {:ok? false :reason (str "the start time of process " pid " cannot be read")}
      (not= start process-start) {:ok? false :reason (str "process " pid " is not the same process (another start time: the pid was reused)")}
      :else (let [l (endpoint/listener pid port)]
              (if (:ok? l)
                {:ok? true}
                {:ok? false :reason (str "port " port ": " (endpoint/reasons (:reason l) (name (:reason l))))})))))

(defn candidates
  "The project's attachable runtimes, from Step 0's runtime headers: live, related to `root`,
   with an endpoint. [{:runtime h :port n :port-file f :process {...} :verified {...}}], each
   with :error when it cannot be used."
  [root {:keys [port]}]
  (for [h (loop/runtimes root)
        :when (:live? h)
        :let [pf (if-let [p (some-> port str parse-long)] {:port p} (port-file-port (:root h)))
              base {:runtime h :pid (:pid h) :process-start (:process-start h)}]]
    (if (:error pf)
      (assoc base :error (:error pf))
      (let [c (assoc base :port (:port pf) :port-file (:file pf))
            v (verify c)
            proc (endpoint/process (:pid h))]
        (cond
          (not (:ok? v)) (assoc c :error (:reason v))
          (not= (:uid proc) (endpoint/uid))
          (assoc c :error "the process belongs to another user")
          :else (assoc c :process proc))))))

(defn negotiate
  "After the endpoint checks: connects, asks the server to describe itself, and checks that the
   server side of this very connection is the process's. {:versions .. :ops ..} or {:error text}.
   Evaluates nothing."
  [{:keys [pid port]}]
  (let [conn (try (nrepl/connect "127.0.0.1" port {:connect-ms 2000}) (catch Exception e {:error (ex-message e)}))]
    (if (:error conn)
      {:error (str "no connection to 127.0.0.1:" port " (" (:error conn) ")")}
      (try
        (let [d (nrepl/describe conn (+ (nrepl/now-ms) 3000))
              c (endpoint/connection pid port (:local-port conn))]
          (cond
            (:error d) {:error "the server did not answer describe like an nREPL server"}
            (not (:ok? c)) {:error (str "the connection was not accepted by process " pid ": " (endpoint/reasons (:reason c) (name (:reason c))))}
            :else d))
        (finally (nrepl/close! conn))))))

;; ------------------------------------------------------------------ the terminal

(defn terminal?
  "Are this process's standard input and output a terminal?"
  []
  (try (zero? (:exit (p/shell {:in :inherit :out :inherit :err :inherit :continue true} "sh" "-c" "test -t 0 && test -t 1")))
       (catch Exception _ false)))

(def no-terminal
  (str "formwork attach needs a terminal: run it yourself in a shell, not through an agent, a "
       "pipe or a harness command. (This is a safeguard against accidents, not proof of a person.)"))

(defn- ask [prompt] (print prompt) (flush) (some-> (read-line) str/trim))

(defn- ago [ms]
  (let [s (quot (- (now) ms) 1000)]
    (cond (< s 90) (str s " s ago") (< s 5400) (str (quot s 60) " min ago") :else (str (quot s 3600) " h ago"))))

(defn- session-line [i s]
  (str "  " i ") " (clean (or (:harness s) "agent") true) (when (:label s) (str " \"" (clean (:label s) true) "\""))
       "  session " (subs (:session s) 0 (min 8 (count (:session s))))
       ", started " (clock (:started-at s)) ", active " (ago (:active-at s))))

(defn open-sessions
  "The registry's sessions on `root` (related roots) that have not ended, the most active first."
  [root]
  (let [c (loop/canonical root)]
    (->> (loop/registered)
         (remove #(integer? (:ended-at %)))
         (filter #(let [r (:root %)] (and c (or (= c r) (fs/starts-with? c r) (fs/starts-with? r c)))))
         (sort-by :active-at >)
         vec)))

(defn- choose-sessions
  "Asks which of `sessions` to admit; returns the chosen ones (possibly none) or :abort."
  [sessions]
  (if (empty? sessions)
    (do (println "No agent session is open on this project (sessions appear here once formwork's hooks")
        (println "have seen them). Admit sessions later with `formwork attach --admit`.")
        [])
    (do (println "Agent sessions on this project:")
        (doseq [[i s] (map-indexed vector sessions)] (println (session-line (inc i) s)))
        (let [a (ask "Admit which sessions? Numbers separated by commas, or Enter for none: ")
              picks (when-not (str/blank? a) (map #(some-> % str/trim parse-long) (str/split a #"[ ,]+")))]
          (cond (str/blank? a) []
                (every? #(and % (<= 1 % (count sessions))) picks) (mapv #(nth sessions (dec %)) (distinct picks))
                :else (do (println "Not understood; nothing was changed.") :abort))))))

(defn- describe-candidate [c d]
  (let [h (:runtime c) proc (:process c)]
    (str/join "\n"
              [(str "  project   " (clean (:root h) true))
               (str "  runtime   " (:runtime h) (when-let [l (get-in h [:watching :loader])] (str " (" (clean l true) ")")) ", reporting since " (clock (get-in h [:watching :since] 0)))
               (str "  process   pid " (:pid c) ", started " (clock (:process-start c)) ", working directory " (clean (:cwd proc) true))
               (str "            " (let [cmd (clean (:command proc) true)] (if (> (count cmd) 160) (str (subs cmd 0 160) " …") cmd)))
               (str "  endpoint  nREPL on 127.0.0.1:" (:port c) (when (:port-file c) (str " (from " (clean (:port-file c) true) ")"))
                    (when-let [v (get-in d [:versions "nrepl"])] (str ", nREPL " (clean v true))))
               (str "  identity  the listening socket and formwork's connection belong to pid " (:pid c)
                    " (" (name (endpoint/platform)) ", from the operating system)")])))

(defn- pick-candidate [root opts]
  (let [cs (vec (candidates root opts))
        usable (filterv (complement :error) cs)
        wanted (:runtime opts)]
    (cond
      (empty? cs) {:error (str "No running process of this project reports through formwork-report, so there is nothing formwork can attach to.\n"
                               "formwork attaches only to a process that reports (docs/attach.md).")}
      wanted (if-let [c (first (filter #(= wanted (get-in % [:runtime :runtime])) cs))]
               (if (:error c) {:error (str "Runtime " wanted ": " (:error c))} {:candidate c})
               {:error (str "No running runtime " wanted " on this project.")})
      (empty? usable) {:error (str "No runtime of this project can be attached:\n"
                                   (str/join "\n" (for [c cs] (str "  " (get-in c [:runtime :runtime]) ": " (:error c)))))}
      (> (count usable) 1) {:error (str "Several runtimes of this project can be attached; name one with --runtime:\n"
                                        (str/join "\n" (for [c usable] (str "  " (get-in c [:runtime :runtime]) "  pid " (:pid c) ", port " (:port c) ", " (get-in c [:runtime :root])))))}
      :else {:candidate (first usable)})))

(defn attach!
  "`formwork attach`: shows the runtime, its endpoint and the process, asks which agent sessions
   to admit, and asks for confirmation. Interactive only."
  [root opts]
  (let [hours (or (some-> (:hours opts) str parse-long) default-hours)]
    (cond
      (not (terminal?)) {:status :failed :text no-terminal}
      (not (<= 1 hours max-hours)) {:status :failed :text (str "--hours must be between 1 and " max-hours " (7 days).")}
      :else
      (let [{:keys [candidate error]} (pick-candidate root opts)]
        (if error
          {:status :failed :text error}
          (let [d (negotiate candidate)]
            (if (:error d)
              {:status :failed :text (str "Not attached: " (:error d))}
              (do
                (println "formwork attach: agents would evaluate code in this running process:")
                (println (describe-candidate candidate d))
                (println (str "  until     " (day-clock (+ (now) (* hours 3600000))) " (" hours " h), unless revoked with `formwork attach --off`"))
                (println)
                (println "Code the agents send runs with this process's full rights: it can read and change its data,")
                (println "files and connections. Results go to the agent's model provider. formwork is not a sandbox.")
                (println)
                (let [chosen (choose-sessions (open-sessions root))]
                  (if (= :abort chosen)
                    {:status :failed :text "Not attached."}
                    (let [a (ask (str "Attach" (when (seq chosen) (str " and admit " (count chosen) " session" (when (> (count chosen) 1) "s"))) "? Type yes: "))]
                      (if (not= "yes" (some-> a str/lower-case))
                        {:status :failed :text "Not attached."}
                        (let [h (:runtime candidate)
                              t (now)
                              g {:grant (str "g" (hex 8))
                                 :root (:root h) :runtime (:runtime h)
                                 :pid (:pid candidate) :process-start (:process-start candidate)
                                 :command (let [c (str (get-in candidate [:process :command]))] (subs c 0 (min 300 (count c))))
                                 :cwd (get-in candidate [:process :cwd])
                                 :port (:port candidate) :port-file (:port-file candidate)
                                 :platform (endpoint/platform)
                                 :nrepl (get-in d [:versions "nrepl"])
                                 :interrupt? (contains? (:ops d) "interrupt")
                                 :granted-at t :expires-at (+ t (* hours 3600000)) :mechanism :terminal
                                 :sessions (into {} (for [s chosen]
                                                      [(:session s) (cond-> {:admitted-at t :via :terminal}
                                                                      (:harness s) (assoc :harness (:harness s))
                                                                      (:label s) (assoc :label (:label s)))]))}]
                          ;; one grant per process: attaching again replaces it
                          (if (update-grants! (fn [gs] (conj (vec (remove #(and (= (:pid %) (:pid g)) (= (:process-start %) (:process-start g))) gs)) g)))
                            {:status :ok
                             :text (str "Attached: runtime " (:runtime h) " (pid " (:pid g) ") until " (day-clock (:expires-at g)) ", grant " (:grant g) ".\n"
                                        (if (seq chosen)
                                          (str "Admitted: " (str/join ", " (map #(subs (:session %) 0 (min 8 (count (:session %)))) chosen)) ".")
                                          "No session admitted yet: `formwork attach --admit` (Pi asks in its own dialog instead).")
                                        "\nEnabling the clj_attached_eval tool is a separate step (docs/attach.md).")}
                            {:status :error :text (str "Could not write " (grants-file) " (its directory must be private).")}))))))))))))))

(defn admit-more!
  "`formwork attach --admit`: admits more open sessions to the project's grant. Interactive."
  [root opts]
  (if-not (terminal?)
    {:status :failed :text no-terminal}
    (let [gs (cond->> (related-grants root) (:runtime opts) (filter #(= (:runtime opts) (:runtime %))))]
      (cond
        (empty? gs) {:status :failed :text "No grant on this project: run `formwork attach` first."}
        (> (count gs) 1) {:status :failed :text (str "Several grants; name one with --runtime: " (str/join ", " (map :runtime gs)))}
        :else
        (let [g (first gs)
              ;; an admission that ended with its session does not hide it: it can be admitted again
              open (remove #(admitted? g (:session %)) (open-sessions root))
              chosen (choose-sessions (vec open))]
          (cond
            (= :abort chosen) {:status :failed :text "Nothing was changed."}
            (empty? chosen) {:status :ok :text "Nothing was changed."}
            (not= "yes" (some-> (ask (str "Admit them to runtime " (:runtime g) " (pid " (:pid g) ")? Type yes: ")) str/lower-case))
            {:status :failed :text "Nothing was changed."}
            :else (let [done (count (filter #(admit! (:grant g) (:session %) :terminal %) chosen))]
                    (if (= done (count chosen))
                      {:status :ok :text (str "Admitted " done " session" (when (> done 1) "s") ".")}
                      {:status :failed :text (str "Admitted " done " of " (count chosen) " sessions: " (grants-file)
                                                  " could not be changed (busy, or its directory is not private). Try again.")}))))))))

(defn revoke!
  "`formwork attach --off`: removes the project's grants (or the one of --runtime). Needs no
   terminal: revoking is always safe."
  [root opts]
  (let [gs (cond->> (filter #(let [c (loop/canonical root) r (:root %)] (and c (or (= c r) (fs/starts-with? c r) (fs/starts-with? r c)))) (grants))
             (:runtime opts) (filter #(= (:runtime opts) (:runtime %))))]
    (if (empty? gs)
      {:status :ok :text "No grant on this project."}
      (let [ids (set (map :grant gs))]
        (if (update-grants! (fn [all] (remove #(ids (:grant %)) all)))
          {:status :ok :text (str "Revoked " (count gs) " grant" (when (> (count gs) 1) "s")
                                  ". An evaluation already running sends no further form; the one being evaluated keeps its deadline.")}
          {:status :failed :text (str "Could not revoke: " (grants-file) " could not be changed (busy or not private). Try again.")})))))

;; ------------------------------------------------------------------ uncertain evaluations (D12)

(defn marker-file [g] (str (fs/path (state-dir) (str (runtime-key g) ".uncertain.edn"))))

(defn uncertain [g] (read-private (marker-file g)))

(defn mark-uncertain! [g m] (write-private! (marker-file g) (pr-str m)))

(defn acknowledge!
  "`formwork attach --ack`: the developer has looked at their process after an evaluation whose
   end formwork could not confirm. Interactive."
  [root _opts]
  (if-not (terminal?)
    {:status :failed :text no-terminal}
    (let [ms (keep #(when-let [m (uncertain %)] [% m]) (related-grants root))]
      (if (empty? ms)
        {:status :ok :text "Nothing to acknowledge."}
        (do
          (doseq [[g m] ms]
            (println (str "Runtime " (:runtime g) " (pid " (:pid g) "): evaluation " (:eval m) " of session "
                          (subs (str (:session m)) 0 (min 8 (count (str (:session m))))) " at " (clock (:at m)) ": " (name (:outcome m))
                          ". It may still be running in that process.")))
          (if (= "yes" (some-> (ask "Have you checked, and may agents evaluate there again? Type yes: ") str/lower-case))
            (do (doseq [[g _] ms] (fs/delete-if-exists (marker-file g)))
                {:status :ok :text "Acknowledged."})
            {:status :failed :text "Nothing was changed."}))))))

;; ------------------------------------------------------------------ status and doctor

(defn status-lines
  "What `formwork attach --status` and `formwork doctor` say about grants on `root`. Reads files
   and the operating system's tables; connects to nothing."
  [root]
  (let [c (loop/canonical root)
        gs (filter #(let [r (:root %)] (and c (or (= c r) (fs/starts-with? c r) (fs/starts-with? r c)))) (grants))]
    (if (empty? gs)
      ["Attached evaluation: no grant on this project (`formwork attach` in a terminal; docs/attach.md)."]
      (concat
       ["Attached evaluation (experimental):"]
       (for [g gs
             :let [v (when-not (expired? g) (verify g))
                   m (uncertain g)]]
         (str/join "\n"
                   (concat
                    [(str "  runtime " (:runtime g) ", pid " (:pid g) " started " (clock (:process-start g)) ", nREPL " (clean (or (:nrepl g) "?") true) " on 127.0.0.1:" (:port g))
                     (str "    " (cond (expired? g) "expired"
                                       (:ok? v) (str "available until " (day-clock (:expires-at g)))
                                       :else (str "not usable: " (:reason v) " (the grant is withdrawn at the next call)")))
                     (str "    granted " (day-clock (:granted-at g)) " in the terminal; identity checked by the operating system (" (name (:platform g)) ")")]
                    (if (empty? (:sessions g))
                      ["    no session admitted"]
                      (for [[sid s] (:sessions g)]
                        (str "    admitted: " (clean (or (:harness s) "agent") true) " " (clean (subs sid 0 (min 8 (count sid))) true)
                             (when (:label s) (str " \"" (clean (:label s) true) "\"")) " (" ({:pi-confirm "Pi's dialog"} (:via s) (name (:via s))) ", " (clock (:admitted-at s)) ")"
                             (when-not (admitted? g sid) " — ended (no longer admitted)"))))
                    (when m [(str "    REFUSING evaluations: evaluation " (:eval m) " (" (name (:outcome m)) ", " (clock (:at m)) ") may still run; `formwork attach --ack` after checking")])
                    (when-not (:interrupt? g) ["    this server offers no interrupt: at a deadline formwork can only stop waiting"]))))))))
