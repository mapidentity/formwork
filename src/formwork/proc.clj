(ns formwork.proc
  "Running a project's own command (its tests, its formatter) with bounds: a deadline, a cap
   on the output kept, no input (a command that falls back to an interactive prompt must not
   wait), and no leftovers — on timeout the whole process tree is stopped, and so it is when
   formwork itself is stopped (a harness that gives up on a hook)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def max-output
  "Characters of output kept: the first quarter and the last three quarters (a test summary is
   at the end); what lies between is replaced by one line."
  2000000)

(defn- collector
  "Keeps at most `max-output` characters of what is added to it."
  []
  {:head (StringBuilder.) :tail (java.util.ArrayDeque.) :tail-len (volatile! 0) :dropped (volatile! 0)})

(defn- add! [{:keys [^StringBuilder head ^java.util.ArrayDeque tail tail-len dropped] :as c} ^String s]
  (locking c
    (let [head-max (quot max-output 4)
          tail-max (- max-output head-max)
          n (count s)
          room (- head-max (.length head))]
      (if (pos? room)
        (do (.append head (subs s 0 (min room n)))
            (when (> n room) (.addLast tail (subs s room)) (vswap! tail-len + (- n room))))
        (do (.addLast tail s) (vswap! tail-len + n)))
      (while (> @tail-len tail-max)
        (let [^String oldest (.removeFirst tail)
              excess (- @tail-len tail-max)]
          (if (> (count oldest) excess)
            (do (.addFirst tail (subs oldest excess)) (vswap! tail-len - excess) (vswap! dropped + excess))
            (do (vswap! tail-len - (count oldest)) (vswap! dropped + (count oldest)))))))))

(defn- text [{:keys [head tail dropped] :as c}]
  (locking c
    (str head
         (when (pos? @dropped) (str "\n[… " @dropped " characters of output left out …]\n"))
         (apply str tail))))

(defn- pump! [c ^java.io.InputStream in]
  (let [r (java.io.InputStreamReader. in "UTF-8")
        buf (char-array 8192)]
    (try
      (loop []
        (let [n (.read r buf)]
          (when (pos? n)
            (add! c (String. buf 0 n))
            (recur))))
      (catch Exception _ nil))))

(defn- system-tool
  "/bin/`tool` when there (a PATH reduced to Babashka's needs may lack it), else `tool`."
  [tool]
  (let [f (str "/bin/" tool)] (if (fs/exists? f) f tool)))

(defn- guardian
  "A shell that stops the processes whose ids formwork writes to its input, one line at a time,
   and continues every one of them when that input ends: when formwork is done with them, fails,
   or is itself killed half-way (the pipe closes with it). So no process stays frozen. It
   ignores the signals a harness or a closed terminal sends. nil when it cannot be started."
  []
  (try (p/process {:out :discard :err :discard}
                  (system-tool "sh") "-c"
                  (str "trap '' HUP INT TERM PIPE; s=; "
                       "while read -r p; do s=\"$s $p\"; kill -s STOP $p 2>/dev/null; done; "
                       "[ -n \"$s\" ] && kill -s CONT $s 2>/dev/null; exit 0"))
       (catch Exception _ nil)))

(defn- freeze!
  "Has `guardian` stop `pids`. Returns at once; `await-stopped!` sees them stop."
  [guardian pids]
  (when (seq pids)
    (let [^java.io.OutputStream in (:in guardian)]
      (.write in (.getBytes (str (str/join " " pids) "\n")))
      (.flush in))))

(def ^:private freeze-pause-ms
  "For tests only: a pause once the tree is frozen, so that a test can kill formwork then."
  0)

(defn- descendants-of [^java.lang.ProcessHandle h]
  (iterator-seq (.iterator (.descendants h))))

(defn- read-proc [f] (String. ^bytes (fs/read-all-bytes f)))   ; slurp fails on /proc: EINVAL

(defn- field [s k] (second (re-find (re-pattern (str "(?m)^" k ":\\s*(\\S+)")) s)))

(defn- ps
  "`ps -o columns` of `pids`, one vector of strings per process still there."
  [columns pids]
  (keep #(let [cs (str/split (str/trim %) #"\s+")] (when (= (count cs) (count (str/split columns #","))) cs))
        (str/split-lines (:out @(p/process {:in "" :out :string :err :discard}
                                           (system-tool "ps") "-o" columns "-p" (str/join "," pids))))))

(defn- running
  "Those of `pids` that run, neither stopped nor ended. From /proc on Linux, `ps` elsewhere;
   nil when neither tells."
  [pids]
  (let [up? #(not (#{\T \t \Z \X} %))]
    (if (fs/exists? "/proc/self/stat")
      (filter #(try (let [s (read-proc (str "/proc/" % "/stat"))]
                      (up? (first (str/triml (subs s (inc (str/last-index-of s ")")))))))
                    (catch Exception _ false))
              pids)
      (try (keep (fn [[p st]] (when (up? (first st)) p)) (ps "pid=,state=" pids))
           (catch Exception _ nil)))))

(defn- await-stopped!
  "Waits until each of `pids` has stopped or ended, or the time is `deadline`. SIGSTOP takes
   effect between system calls: a process that was forking when it came has its child by then,
   so the next listing finds that child."
  [pids deadline]
  (loop [left pids]
    (when (and (seq left) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 2)
      (recur (running left)))))

(defn- holding-term
  "Those of `pids` on which SIGTERM would not act now: they ignore it, or every thread blocks
   it. Known on Linux (/proc) only: macOS's ps reports no such masks."
  [pids]
  (let [held? #(bit-test (Long/parseUnsignedLong % 16) 14)]   ; SIGTERM, 15
    (set (when (fs/exists? "/proc/self/status")
           (filter #(try (or (held? (field (read-proc (str "/proc/" % "/status")) "SigIgn"))
                             (every? (fn [t] (held? (field (read-proc (str t "/status")) "SigBlk")))
                                     (fs/list-dir (str "/proc/" % "/task"))))
                         (catch Exception _ false))
                   pids)))))

(defn stop-tree!
  "Stops a process started by `run` and every process it started. Listing the descendants and
   then stopping them is not enough: a child forked in between outlives its stopped parent,
   reparented and no longer a descendant. So on POSIX systems the tree is frozen first: SIGSTOP
   to the process and, once it has stopped, to each descendant found, listing again until a
   listing finds no new one (a stopped process starts nothing), for 2 s at most. Then SIGTERM to
   each, with the start-time check of ProcessHandle, and SIGCONT so that they act on it (a JVM
   then runs its shutdown hooks); on Linux SIGKILL instead to one that ignores or blocks
   SIGTERM: a shell stopped where it blocks signals around a fork (dash does) would, once
   continued, start one more process before acting on it. The stops and the final SIGCONT go
   through a `guardian`, so that the tree is continued even if formwork is killed half-way or
   fails: never left frozen. On Windows, when the process has already ended, or when no guardian
   can be started, it is babashka.process's destroy-tree. A process that had already left the
   tree (a daemon that detached itself) is not found either way."
  [proc]
  (let [^java.lang.ProcessHandle root (.toHandle ^Process (:proc proc))
        pid #(.pid ^java.lang.ProcessHandle %)]
    (if-let [g (and (not (fs/windows?)) (.isAlive root) (guardian))]
      (try
        (let [deadline (+ (System/currentTimeMillis) 2000)]   ; a process that cannot stop now
          (freeze! g [(pid root)])
          (await-stopped! [(pid root)] deadline)
          (let [found (loop [seen {}]
                        (let [fresh (remove #(contains? seen (pid %)) (descendants-of root))]
                          (if (or (empty? fresh) (>= (System/currentTimeMillis) deadline))
                            (concat (vals seen) fresh)
                            (do (freeze! g (map pid fresh))
                                (await-stopped! (map pid fresh) deadline)
                                (recur (into seen (map (juxt pid identity)) fresh))))))
                all (cons root found)
                held (holding-term (map pid all))]
            (when (pos? freeze-pause-ms) (Thread/sleep (long freeze-pause-ms)))
            (run! #(if (held (pid %))
                     (.destroyForcibly ^java.lang.ProcessHandle %)
                     (.destroy ^java.lang.ProcessHandle %))
                  all)))
        (finally
          ;; the guardian continues every process it stopped once its input ends
          (try (.close ^java.io.OutputStream (:in g)) (catch Exception _ nil))
          (deref g 2000 nil)))
      (p/destroy-tree proc))
    proc))

(defn run
  "Runs `command` (a vector, no shell) in `dir`. Options: :timeout-ms, :env (added to the
   environment). Returns {:exit n :out text} with stderr merged into stdout, or
   {:timed-out? true :out text-so-far} after the process tree was stopped, or {:error msg}
   when it could not be started."
  [dir command {:keys [timeout-ms env]}]
  (let [proc (try (apply p/process {:dir (str dir) :in "" :out :stream :err :out
                                    :extra-env (or env {})
                                    :shutdown stop-tree!}
                         command)
                  (catch Exception e e))]
    (if (instance? Exception proc)
      {:error (str "`" (first command) "` could not be started: " (ex-message proc))}
      (let [c (collector)
            reading (future (pump! c (:out proc)))
            result (deref proc (or timeout-ms 600000) ::timeout)]
        (if (= ::timeout result)
          (do (stop-tree! proc)
              (deref reading 2000 nil)
              {:timed-out? true :out (text c)})
          ;; a process left behind by the command can hold the output open: wait briefly, then
          ;; take what has arrived
          (do (when (= ::open (deref reading 5000 ::open)) (stop-tree! proc))
              {:exit (:exit result) :out (text c)}))))))
