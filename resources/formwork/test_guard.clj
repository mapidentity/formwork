;; Loaded into a JVM that runs clojure.test: explicitly (clojure.main -i, as `formwork test`
;; does) or by the guard on the user-level classpath (guard/user.clj). Loading it twice is
;; harmless: the second time does nothing.
;;
;; 1. clojure.test prints the actual value of a failing assertion in full. When that value
;;    is an infinite lazy sequence - a common result of a bug in sequence code - the report
;;    never ends: the JVM prints until it runs out of memory, minutes later. Values in
;;    failure and error reports are therefore abbreviated; the code under test runs with the
;;    default printer settings.
;;
;; 2. A test that waits for something that never happens (a promise nobody delivers, a lock
;;    held by a thread that waits for this one) gives no output at all until some outer
;;    timeout kills the JVM. A watchdog notices the stall after FORMWORK_TEST_STALL_S seconds
;;    (default 20, 0 = off), prints which test hangs and where every thread is waiting, and
;;    ends the run. Only a running test is ever stopped this way - a server whose main thread
;;    waits on a promise is none of the watchdog's business. FORMWORK_TEST_DEADLINE_S
;;    (optional) does the same for a run that is merely too slow, e.g. spinning in a loop.
;; Two top-level forms: the second refers to namespaces the first one loads.
(when (nil? (System/getProperty "formwork.test-guard"))
  (System/setProperty "formwork.test-guard" "loading")
  (require 'clojure.test)
  (load-file (str (.getParent (java.io.File. ^String *file*)) "/hang.clj")))

(when (= "loading" (System/getProperty "formwork.test-guard"))
(System/setProperty "formwork.test-guard" "installed")

(doseq [k [:fail :error]]
  (let [original (get-method clojure.test/report k)]
    (.addMethod ^clojure.lang.MultiFn clojure.test/report k
                (fn [m]
                  (binding [*print-length* (or *print-length* 100)
                            *print-level* (or *print-level* 12)]
                    (original m))))))

(let [state (atom {:thread (Thread/currentThread) :var nil :since (System/currentTimeMillis)})
      env-s (fn [k default] (or (some-> (System/getenv k) parse-long) default))
      stall-s (env-s "FORMWORK_TEST_STALL_S" 20)
      deadline-s (env-s "FORMWORK_TEST_DEADLINE_S" nil)
      ^java.io.PrintStream out System/out]
  (doseq [[k f] {:begin-test-var (fn [m] (reset! state {:thread (Thread/currentThread) :var (:var m) :since (System/currentTimeMillis)}))
                 :end-test-var (fn [_] (swap! state assoc :var nil :since (System/currentTimeMillis)))}]
    (let [original (get-method clojure.test/report k)]
      (.addMethod ^clojure.lang.MultiFn clojure.test/report k (fn [m] (f m) (original m)))))
  (when (or (pos? stall-s) deadline-s)
    (doto (Thread.
           ^Runnable
           (fn []
             (when-let [{:keys [reason]} (formwork.hang/watch
                                          (cond-> {:thread #(let [{:keys [thread var]} @state] (when var thread))
                                                   :stall-ms (if (pos? stall-s) (* 1000 stall-s) Long/MAX_VALUE)}
                                            deadline-s (assoc :deadline-ms (* 1000 deadline-s))))]
               (let [{v :var since :since} @state
                     where (if v
                             (str (symbol (str (ns-name (:ns (meta v)))) (str (:name (meta v))))
                                  " (running for " (quot (- (System/currentTimeMillis) since) 1000) " s)")
                             "outside a test (while loading code or in a fixture)")]
                 (.println out
                           (str "\n"
                                (if (= :stalled reason)
                                  (str "TEST STALLED in " where ": it waits for something that never happens - "
                                       "nothing in the JVM has used the CPU for " stall-s " s. The run was stopped.")
                                  (str "TEST TIMED OUT in " where ": the run was stopped after " deadline-s " s."))
                                "\nThreads inside project code:\n"
                                (or (formwork.hang/report) "  (none)")))
                 (.flush out)
                 (.halt (Runtime/getRuntime) 3))))
           "formwork-test-watchdog")
      (.setDaemon true)
      (.start))))
)
