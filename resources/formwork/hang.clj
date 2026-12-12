;; formwork hang diagnostics — loaded into the project JVM by repl_server.clj and test_guard.clj.
;;
;; "It hangs" is the least informative thing a program can tell its developer, and an agent
;; cannot attach a debugger. This file answers the two questions that matter with facts the
;; JVM already has:
;;
;;   is it stuck or just slow?   a thread that waits (without a timeout) on a promise, future,
;;                               lock, latch or queue while the whole JVM uses no CPU will
;;                               not wake up by itself;
;;   where?                      for every thread that is inside project code: what it waits
;;                               for and the project frames that got it there.
;;
;; No dependencies beyond Clojure and java.lang.management.
(ns formwork.hang
  (:require [clojure.main :as main]
            [clojure.string :as str])
  (:import (java.lang.management ManagementFactory ThreadInfo)))

(def ^:private not-project
  #"^(java\.|javax\.|jdk\.|sun\.|com\.sun\.|clojure\.lang\.|clojure\.core\$|clojure\.core\.|clojure\.main(\$|$)|clojure\.test\$|clojure\.spec\.|cognitect\.test_runner|kaocha\.|nrepl\.|formwork\.)")

(defn- project-frame? [^StackTraceElement el]
  (let [cls (.getClassName el)]
    (and (not (re-find not-project cls))
         (not (re-find #"^user\$eval\d+\.invoke(Static)?$" (str cls "." (.getMethodName el)))))))

(defn- frame-str [^StackTraceElement el]
  (let [[n f] (str/split (main/demunge (.getClassName el)) #"/" 2)
        f (some-> f (str/replace #"--\d+" "") (str/replace #"/.*$" ""))]
    (str n (when f (str "/" f)) " (" (.getFileName el) ":" (.getLineNumber el) ")")))

(def ^:private waits
  ;; [pattern over "class.method", kind, description], most telling first: the first pattern
  ;; that matches any frame between the top of the stack and the innermost project frame wins
  [[#"^clojure\.core\$promise\$reify.*\.deref$" :sync "deref of a promise that nobody has delivered"]
   [#"^clojure\.core\$future_call\$reify.*\.deref$|^java\.util\.concurrent\.FutureTask\.get$" :sync "deref of a future that has not finished"]
   [#"^clojure\.lang\.Delay\." :sync "deref of a delay that another thread is computing"]
   [#"^clojure\.core\$await" :sync "await on an agent"]
   [#"^clojure\.lang\.LockingTransaction\." :sync "a ref transaction that keeps retrying or waits for another transaction"]
   [#"^java\.lang\.Thread\.sleep" :sleep "Thread/sleep"]
   [#"^java\.lang\.Process(Impl)?\.waitFor$" :io "waiting for a child process"]
   [#"^(sun\.nio\.ch\.|java\.net\.|java\.io\.FileInputStream\.|java\.io\.BufferedInputStream\.|java\.io\.InputStreamReader\.|java\.io\.Console\.)" :io "blocking I/O"]
   [#"^java\.util\.concurrent\.CountDownLatch\.await$" :sync "CountDownLatch.await"]
   [#"^java\.util\.concurrent\.CyclicBarrier\." :sync "CyclicBarrier.await"]
   [#"^java\.util\.concurrent\.Semaphore\." :sync "acquiring a Semaphore"]
   [#"^java\.util\.concurrent\.\w*(Queue|Deque|Exchanger)\.(take|put|transfer|exchange)\w*$" :sync "a blocking queue operation (the queue is empty or full)"]
   [#"^java\.util\.concurrent\.locks\.\w+(\$\w+)?\.(lock|acquire)\w*$" :sync "acquiring a lock held by another thread"]
   [#"^java\.util\.concurrent\.(ThreadPoolExecutor|ForkJoinPool|AbstractExecutorService)\.(awaitTermination|invokeAll|invokeAny)$" :sync "waiting for an executor"]
   [#"^java\.lang\.Thread\.join" :sync "Thread.join"]
   [#"^java\.lang\.Object\.wait" :sync "Object.wait (nobody calls notify)"]])

(defn- classify
  "What a thread is doing: {:kind :sync|:sleep|:io|:monitor|:running|:waiting :text s :timed? b}."
  [^ThreadInfo info]
  (let [state (str (.getThreadState info))
        timed? (= "TIMED_WAITING" state)
        ;; the frames of the blocking call itself: everything above the project code that made it
        frames (->> (.getStackTrace info)
                    (take-while #(not (project-frame? %)))
                    (take 30)
                    (map (fn [^StackTraceElement el] (str (.getClassName el) "." (.getMethodName el)))))
        hit (some (fn [[re kind text]] (when (some #(re-find re %) frames) {:kind kind :text text})) waits)]
    (cond
      (= "BLOCKED" state)
      {:kind :monitor :timed? false
       :text (str "waiting to enter a `locking` block"
                  (when-let [owner (.getLockOwnerName info)] (str " held by thread \"" owner "\"")))}
      (and hit (#{"WAITING" "TIMED_WAITING"} state))
      (assoc hit :timed? timed? :text (str (:text hit) (when (and timed? (not= :sleep (:kind hit))) " (with a timeout)")))
      (and hit (= :io (:kind hit))) (assoc hit :timed? false)
      (= "RUNNABLE" state) {:kind :running :text "running" :timed? false}
      :else {:kind :waiting :text (str/lower-case state) :timed? timed?})))

(defn- thread-infos []
  (let [bean (ManagementFactory/getThreadMXBean)]
    (remove nil? (.getThreadInfo bean (.getAllThreadIds bean) 200))))

(defn cpu-nanos
  "CPU time used so far by all live Java threads."
  []
  (let [bean (ManagementFactory/getThreadMXBean)]
    (reduce + 0 (keep (fn [id] (let [t (.getThreadCpuTime bean id)] (when (pos? t) t))) (.getAllThreadIds bean)))))

(defn thread-state
  "{:kind :text :timed?} of one thread, or nil when it is gone."
  [^Thread t]
  (some-> (.getThreadInfo (ManagementFactory/getThreadMXBean) (.getId t) 200) classify))

(defn stuck?
  "True when `t` is waiting, with no timeout, for something only another thread can do."
  [^Thread t]
  (let [{:keys [kind timed?]} (thread-state t)]
    (and (#{:sync :monitor} kind) (not timed?))))

(defn report
  "Text describing every thread that is inside project code: what it is waiting for and
   where (innermost project frames first). Threads with the same stack are merged."
  ([] (report nil))
  ([{:keys [max-threads max-frames] :or {max-threads 8 max-frames 4}}]
   (let [me (.getId (Thread/currentThread))
         entries (for [^ThreadInfo info (thread-infos)
                       :when (not= me (.getThreadId info))
                       :let [frames (->> (.getStackTrace info) (filter project-frame?) (map frame-str) dedupe (take max-frames) vec)]
                       :when (seq frames)]
                   {:name (.getThreadName info) :what (classify info) :frames frames})
         groups (->> entries
                     (group-by (juxt (comp :text :what) :frames))
                     vals
                     (sort-by (fn [g] [(if (= "main" (:name (first g))) 0 1) (- (count g))])))]
     (when (seq groups)
       (str/join
        "\n"
        (concat
         (for [g (take max-threads groups)
               :let [{:keys [name what frames]} (first g)]
               line (cons (str "  thread \"" name "\""
                               (when (> (count g) 1) (str " (and " (dec (count g)) " more with the same stack)"))
                               " - " (:text what))
                          (map #(str "      " %) frames))]
           line)
         (when (> (count groups) max-threads)
           [(str "  ... and " (- (count groups) max-threads) " more groups of threads")])))))))

(defn watch
  "Blocks until the work is done, the watched thread is found stuck, or the deadline passes.
   Returns nil when done, else {:reason :stalled|:deadline :after-ms n}.

     :await    (fn [ms]) waits up to ms for the work to finish, truthy when it has
               (default: just sleeps - for a watchdog that never sees the end)
     :thread   (fn []) the thread to watch
     :stall-ms, :deadline-ms, :poll-ms

   Stalled means: for `stall-ms` the JVM has used (almost) no CPU and the watched thread is
   waiting without timeout on a promise, future, lock, latch or queue."
  [{:keys [await thread stall-ms deadline-ms poll-ms]
    :or {stall-ms 20000 poll-ms 500 await (fn [ms] (Thread/sleep (long ms)) false)}}]
  (let [t0 (System/currentTimeMillis)]
    (loop [samples clojure.lang.PersistentQueue/EMPTY]
      (if (await poll-ms)
        nil
        (let [now (System/currentTimeMillis)
              samples (conj samples [now (cpu-nanos)])
              samples (loop [s samples] (if (and (next s) (>= (- now (first (second s))) stall-ms)) (recur (pop s)) s))
              [t-old cpu-old] (peek samples)
              idle? (and (>= (- now t-old) stall-ms)
                         (< (- (cpu-nanos) cpu-old) 250000000))]
          (cond
            (and deadline-ms (>= (- now t0) deadline-ms)) {:reason :deadline :after-ms (- now t0)}
            (and idle? (some-> (thread) stuck?)) {:reason :stalled :after-ms (- now t0)}
            :else (recur samples)))))))
