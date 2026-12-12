;; formwork's test runner for Babashka projects, started as
;;   bb [--config <project>/bb.edn] bb_test_runner.clj '<edn options>'
;; with the options {:root :paths :test-paths :extra-deps :target} (see formwork.runtime).
;;
;; Used for a Babashka project that declares no test command of its own, and for running a
;; single namespace or test. It loads the same guard as a project's own task gets
;; (bb_test_guard.clj), runs the namespaces ending in -test (all of the test directory's
;; namespaces when none does), prints the plain clojure.test report, and reports a
;; namespace that does not load with file, line and column.
(require '[babashka.classpath :as cp]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[clojure.test :as t])

(def opts (edn/read-string (first *command-line-args*)))
(def root (:root opts))

(when (seq (:extra-deps opts))
  ((requiring-resolve 'babashka.deps/add-deps) {:deps (:extra-deps opts)}))
(doseq [p (:paths opts)] (cp/add-classpath p))

(defn- relative [file]
  (let [f (str file)
        prefix (str root java.io.File/separator)]
    (if (str/starts-with? f prefix) (subs f (count prefix)) f)))

(defn- ns-of [^java.io.File f]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader f))]
      (loop []
        (let [form (read {:read-cond :allow :eof ::eof} r)]
          (cond (= ::eof form) nil
                (and (seq? form) (= 'ns (first form)) (symbol? (second form))) (second form)
                :else (recur)))))
    (catch Throwable _ nil)))

(def test-nses
  (let [all (->> (:test-paths opts)
                 (mapcat #(file-seq (io/file %)))
                 (filter #(and (.isFile ^java.io.File %) (re-find #"\.(clj|cljc|bb)$" (.getName ^java.io.File %))))
                 (keep ns-of)
                 distinct
                 sort)
        named (filter #(str/ends-with? (str %) "-test") all)]
    ;; the convention of clojure.test runners: namespaces ending in -test; else all of them
    (vec (if (seq named) named all))))

;; the reporting safeguards, shared with project tasks run under `bb --init`
(load-file (str (.getParent (java.io.File. ^String *file*)) "/bb_test_guard.clj"))

;; ------------------------------------------------------------------ running

(defn- load-error [ns-sym ^Throwable e]
  (let [{:keys [file line column]} (ex-data e)]
    (str "Could not load " ns-sym ": " (or (ex-message e) (.getName (class e)))
         (when line (str "\n  at " (relative (or file "?")) ":" line (when column (str ":" column)))))))

(defn- load! [ns-sym]
  (try (require ns-sym) nil
       (catch Throwable e (load-error ns-sym e))))

(defn- run-var [v]
  (binding [t/*report-counters* (ref t/*initial-report-counters*)]
    (t/do-report {:type :begin-test-ns :ns (:ns (meta v))})
    (t/test-vars [v])
    (let [counters @t/*report-counters*]
      (t/do-report (assoc counters :type :summary))
      counters)))

(let [target (:target opts)
      [ns-part var-part] (when (not= "all" target) (str/split target #"/" 2))
      nses (if (= "all" target) test-nses [(symbol ns-part)])
      failure (some load! nses)]
  (cond
    failure
    (do (println failure) (flush) (System/exit 1))

    (empty? nses)
    (do (println "No test namespaces found in" (str/join ", " (map relative (:test-paths opts))))
        (System/exit 1))

    :else
    (let [{:keys [fail error]}
          (if var-part
            (if-let [v (ns-resolve (symbol ns-part) (symbol var-part))]
              (run-var v)
              (do (println (str "No test " target " found.")) (System/exit 1)))
            (apply t/run-tests nses))]
      (flush)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
