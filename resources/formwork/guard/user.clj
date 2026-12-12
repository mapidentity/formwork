;; formwork JVM guard — on the classpath of every Clojure JVM a user starts, through one
;; entry in the user-level deps.edn:
;;
;;   {:deps {formwork/guard {:local/root "<dir of this file>"}}}
;;
;; Clojure loads the first user.clj on the classpath at start-up (a project's own user.clj
;; comes first and wins; then this guard is simply not active). All this file does is wait
;; for clojure.test to be loaded and then load test_guard.clj from the directory above:
;; abbreviated failure reports and the stall watchdog, for test runs started in any way -
;; `clojure -M:test` in a shell, a REPL, an editor. Programs that never load clojure.test
;; are not touched. Switch it off with -Dformwork.guard=off.
;;
;; Timing: the `ns` form of clojure.test registers the namespace as loaded before any of its
;; functions exist, so the watch on the loaded libs only arms a second watch, on one of the
;; last vars clojure.test defines; the guard is installed when that var gets its value.
(when-not (= "off" (System/getProperty "formwork.guard"))
  (try
    (let [url (.getResource (clojure.lang.RT/baseLoader) "formwork_guard_marker")
          dir (some-> url .getPath java.io.File. .getParentFile .getParentFile)
          install (fn []
                    (when (and dir (nil? (System/getProperty "formwork.test-guard")))
                      (load-file (str (java.io.File. ^java.io.File dir "test_guard.clj")))))
          loaded? (fn [] (some-> (find-ns 'clojure.test) (ns-resolve 'successful?) bound?))
          arm (fn []
                (if (loaded?)
                  (install)
                  (add-watch (intern 'clojure.test 'successful?) ::formwork-guard
                             (fn [k v _ _]
                               (remove-watch v k)
                               (try (install) (catch Throwable _ nil))))))
          libs @#'clojure.core/*loaded-libs*]
      (if (contains? @libs 'clojure.test)
        (arm)
        (add-watch libs ::formwork-guard
                   (fn [k r _ new]
                     (when (contains? new 'clojure.test)
                       (remove-watch r k)
                       (try (arm) (catch Throwable _ nil)))))))
    (catch Throwable _ nil)))
