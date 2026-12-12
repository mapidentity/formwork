;; formwork's test guard for Babashka: loaded before a project's own `bb test` task
;; (`bb --init bb_test_guard.clj test`) and by formwork's runner (bb_test_runner.clj).
;; It changes how failures are reported, never what the tests do:
;;   * values in failure and error reports are printed with limits: an infinite lazy
;;     sequence in a failing assertion would otherwise print until memory runs out;
;;   * paths in failure and error reports are relative to the directory the agent works in
;;     (FORMWORK_REPORT_ROOT, else the working directory);
;;   * FORMWORK_TEST_DEADLINE_S ends a run that takes too long, naming the running test.
;;     (A JVM run is also stopped when it stalls; Babashka cannot see thread CPU time, so
;;     here only the deadline applies.)
;; Loading it twice does nothing the second time.
(require '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[clojure.test :as t])

(when-not (System/getProperty "formwork.bb-test-guard")
(System/setProperty "formwork.bb-test-guard" "installed")

(def ^:private guard-root
  (str (fs/absolutize (or (not-empty (System/getenv "FORMWORK_REPORT_ROOT")) (System/getProperty "user.dir")))))

(defn- shorten
  "Report text with the project root removed from the paths in it. (Babashka's printer takes
   the file of a `FAIL in` header from the test var, not from the report, so the text is
   rewritten rather than the report.)"
  [text]
  (str/replace text (str guard-root java.io.File/separator) ""))

;; Babashka's built-in report printer does not see *print-length* bound here, so the values
;; are rendered with limits first and handed on as symbols that print as they are.
(defn- bounded [x]
  (if (instance? Throwable x)
    x
    (symbol (binding [*print-length* (or *print-length* 100)
                      *print-level* (or *print-level* 12)]
              (pr-str x)))))

;; (defmethod, not .addMethod: Babashka dispatches through the multimethod it defines)
(doseq [k [:fail :error]]
  (let [original (get-method t/report k)]
    (defmethod t/report k [m]
      (let [w (java.io.StringWriter.)]
        (binding [t/*test-out* w]
          (original (-> m (update :expected bounded) (update :actual bounded))))
        (t/with-test-out
          (print (shorten (str w)))
          (flush))))))

(def running (atom {:var nil :since (System/currentTimeMillis)}))

(doseq [[k f] {:begin-test-var (fn [m] (reset! running {:var (:var m) :since (System/currentTimeMillis)}))
               :end-test-var (fn [_] (swap! running assoc :var nil))}]
  (let [original (get-method t/report k)]
    (defmethod t/report k [m] (f m) (original m))))

(when-let [deadline-s (some-> (System/getenv "FORMWORK_TEST_DEADLINE_S") parse-long)]
  (let [^java.io.PrintStream out System/out]
    (doto (Thread.
           ^Runnable
           (fn []
             (Thread/sleep (* 1000 deadline-s))
             (let [{v :var since :since} @running
                   where (if v
                           (str (symbol (str (ns-name (:ns (meta v)))) (str (:name (meta v))))
                                " (running for " (quot (- (System/currentTimeMillis) since) 1000) " s)")
                           "outside a test (while loading code or in a fixture)")]
               (.println out (str "\nTEST TIMED OUT in " where ": the run was stopped after " deadline-s " s."))
               (.flush out)
               (.halt (Runtime/getRuntime) 3))))
      (.setDaemon true)
      (.start))))

)
