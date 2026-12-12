(ns formwork.proc
  "Running a project's own command (its tests, its formatter) with bounds: a deadline, a cap
   on the output kept, no input (a command that falls back to an interactive prompt must not
   wait), and no leftovers — on timeout the whole process tree is stopped, and so it is when
   formwork itself is stopped (a harness that gives up on a hook)."
  (:require [babashka.process :as p]))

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

(defn run
  "Runs `command` (a vector, no shell) in `dir`. Options: :timeout-ms, :env (added to the
   environment). Returns {:exit n :out text} with stderr merged into stdout, or
   {:timed-out? true :out text-so-far} after the process tree was stopped, or {:error msg}
   when it could not be started."
  [dir command {:keys [timeout-ms env]}]
  (let [proc (try (apply p/process {:dir (str dir) :in "" :out :stream :err :out
                                    :extra-env (or env {})
                                    :shutdown p/destroy-tree}
                         command)
                  (catch Exception e e))]
    (if (instance? Exception proc)
      {:error (str "`" (first command) "` could not be started: " (ex-message proc))}
      (let [c (collector)
            reading (future (pump! c (:out proc)))
            result (deref proc (or timeout-ms 600000) ::timeout)]
        (if (= ::timeout result)
          (do (p/destroy-tree proc)
              (deref reading 2000 nil)
              {:timed-out? true :out (text c)})
          ;; a process left behind by the command can hold the output open: wait briefly, then
          ;; take what has arrived
          (do (when (= ::open (deref reading 5000 ::open)) (p/destroy-tree proc))
              {:exit (:exit result) :out (text c)}))))))
