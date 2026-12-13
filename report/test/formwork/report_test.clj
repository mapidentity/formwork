(ns formwork.report-test
  "The library on its own, with nothing but Clojure: run on the JVM and in Babashka
   (`bb test:report`)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [formwork.report :as report]))

(def ^:dynamic *dir* nil)

(defn- temp-dir []
  (let [d (.toFile (java.nio.file.Files/createTempDirectory "formwork-report-" (into-array java.nio.file.attribute.FileAttribute [])))]
    (.deleteOnExit d)
    d))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f) (run! delete-tree (.listFiles f)))
  (.delete f))

(use-fixtures :each
  (fn [t]
    (let [d (temp-dir)]
      (binding [*dir* d]
        (with-redefs-fn {#'formwork.report/base-dir (fn [] d)}
          (fn []
            (reset! @#'formwork.report/runtime nil)
            (try (t) (finally (reset! @#'formwork.report/runtime nil) (delete-tree d)))))))))

(defn- loop-dir [] (io/file *dir* "loop"))

(defn- events []
  (->> (.listFiles (loop-dir))
       (filter #(str/ends-with? (.getName ^java.io.File %) ".events"))
       (sort-by #(.getName ^java.io.File %))
       (mapcat #(str/split-lines (slurp %)))
       (map edn/read-string)))

(defn- header []
  (edn/read-string (slurp (first (filter #(str/ends-with? (.getName ^java.io.File %) ".runtime.edn")
                                         (.listFiles (loop-dir)))))))

(defn- source! [text]
  (let [f (io/file *dir* "src" "demo" "views.clj")]
    (io/make-parents f)
    (spit f text)
    (str f)))

(deftest header-and-events
  (let [f (source! "(ns demo.views)\n")]
    (report/watching! {:loader "test" :paths ["src"]})
    (report/load! f (constantly nil))
    (let [h (header) [e] (events)]
      (is (= 1 (:v h)))
      (is (re-matches #"r[0-9a-f]{16}" (:runtime h)))
      (is (= (.pid (java.lang.ProcessHandle/current)) (:pid h)))
      (is (= {:loader "test" :paths ["src"]} (dissoc (:watching h) :since)))
      (is (re-find #"^\{:v 1, :id \"r[0-9a-f]{16}-1\", :type :load/finished, :runtime "
                   (first (str/split-lines (slurp (first (filter #(str/ends-with? (.getName ^java.io.File %) ".events")
                                                                 (.listFiles (loop-dir))))))))
          "common keys first, for people reading the file")
      (is (= {:type :load/finished :status :loaded :basis :bracketed :seq 1 :runtime (:runtime h)}
             (select-keys e [:type :status :basis :seq :runtime])))
      (is (= (report/content-hash "(ns demo.views)\n") (:hash e))))))

(deftest load-keeps-value-and-exception
  (let [f (source! "(ns demo.views)\n")
        ex (RuntimeException. "the project's own")]
    (is (= :v (report/load! f (constantly :v))))
    (is (identical? ex (try (report/load! f #(throw ex)) (catch Throwable t t))))
    (let [e (last (events))]
      (is (= :failed (:status e)))
      (is (= {:class "java.lang.RuntimeException" :message "the project's own"} (:error e))))))

(deftest compiler-errors-carry-their-position
  (let [f (source! "(ns demo.views)\n\n(defn card [r]\n  (recipe-badg r))\n")]
    (try (report/load! f #(load-file f)) (catch Throwable _ nil))
    (let [{:keys [error]} (last (events))]
      (is (str/includes? (:message error) "recipe-badg"))
      ;; the JVM names the line of the symbol; Babashka the line of the top-level form
      (is (#{3 4} (:line error))))))

(deftest the-hash-says-which-text
  (let [f (source! "(ns demo.views)\n")]
    (testing "changed during the load: no hash"
      (report/load! f #(spit f "(ns demo.views)\n;; changed\n"))
      (is (= {:basis :unknown} (select-keys (last (events)) [:basis :hash]))))
    (testing "loaded! with the text the loader read: exact"
      (report/loaded! f {:content "(ns demo.views)\n;; changed\n"})
      (is (= [:exact (report/content-hash "(ns demo.views)\n;; changed\n")] ((juxt :basis :hash) (last (events))))))
    (testing "loaded! without it: unknown"
      (report/loaded! f)
      (is (= :unknown (:basis (last (events))))))))

(deftest values-are-printed-with-limits
  (report/show! (range) {:label "nat"})
  (report/show! (apply str (repeat 100000 "q")))
  (report/show! (reify Object (toString [_] (throw (ex-info "no" {})))))
  (let [[a b c] (events)]
    (is (str/starts-with? (:value a) "(0 1 2"))
    (is (str/ends-with? (:value a) "49 ...)"))
    (is (:truncated? a))
    (is (<= (count (:value b)) 4002))
    (is (:truncated? b))
    (is (str/starts-with? (:value c) "#unprintable"))))

(deftest addresses-are-bounded
  (is (nil? (report/pointed! {:colour "red"})) "no known facet: nothing reported")
  (report/pointed! {:var "demo.views/card" :myapp/flow {:calls (range) :s (apply str (repeat 500 "s"))}}
                   {:via "inspector" :to {:session "abc"} :ttl-s 99999})
  (let [e (last (events))]
    (is (= 20 (count (get-in e [:address :myapp/flow :calls]))))
    (is (<= (count (get-in e [:address :myapp/flow :s])) 201))
    (is (= {:session "abc"} (:to e)))
    (is (<= (- (:expires-at e) (:at e)) 3600000) "at most an hour")))

(deftest off-means-nothing-at-all
  (System/setProperty "formwork.report" "off")
  (try
    (is (= 7 (report/load! "x.clj" (constantly 7))))
    (is (nil? (report/pointed! {:var "a/b"})))
    (is (not (.exists (loop-dir))))
    (finally (System/clearProperty "formwork.report"))))

(deftest a-reporting-failure-is-swallowed
  (with-redefs-fn {#'formwork.report/base-dir (fn [] (io/file "/proc/1/formwork-not-here"))}
    (fn []
      (is (= 3 (report/load! "x.clj" (constantly 3))))
      (is (nil? (report/show! 1)))
      (is (= 2 (:dropped (report/status)))))))

(deftest segments-rotate
  (dotimes [_ 200] (report/show! (apply str (repeat 3000 "r"))))
  (let [segs (filter #(str/ends-with? (.getName ^java.io.File %) ".events") (.listFiles (loop-dir)))]
    (is (= 2 (count segs)))
    (is (every? #(<= (.length ^java.io.File %) 262144) segs))))

(defn- private! [^java.io.File f dir?]
  (when (contains? (.supportedFileAttributeViews (java.nio.file.FileSystems/getDefault)) "posix")
    (java.nio.file.Files/setPosixFilePermissions
     (.toPath f) (java.nio.file.attribute.PosixFilePermissions/fromString (if dir? "rwx------" "rw-------")))))

(deftest sessions-are-read-not-written
  (testing "nothing known: an empty list, and no directory made"
    (is (= [] (report/sessions)))
    (is (not (.exists (io/file (loop-dir) "sessions")))))
  (let [d (io/file (loop-dir) "sessions")
        here (.getCanonicalPath (io/file (System/getProperty "user.dir")))
        now (System/currentTimeMillis)
        entry (fn [sid m] (let [f (io/file d (str sid ".edn"))]
                            (spit f (pr-str (merge {:v 1 :session sid :root here :started-at now :active-at now} m)))
                            (private! f false)))]
    (.mkdirs d)
    (private! (loop-dir) true)
    (private! d true)
    (entry "a" {:harness "claude-code" :active-at (- now 1000)})
    (entry "b" {:harness "pi" :label "tests"})
    (entry "c" {:root (.getCanonicalPath (io/file here "sub")) :active-at (- now 500)})
    (entry "ended" {:ended-at now})
    (entry "idle" {:active-at (- now (* 3 60 60 1000))})
    (entry "elsewhere" {:root "/nowhere/near"})
    (spit (io/file d "broken.edn") "{:v 1 :session")
    (testing "this project's sessions, the most recently active first"
      (is (= ["b" "c" "a"] (mapv :session (report/sessions))))
      (is (= {:session "b" :harness "pi" :label "tests"} (select-keys (first (report/sessions)) [:session :harness :label]))))
    (testing "{:all? true} adds the ended and the idle"
      (is (= #{"a" "b" "c" "ended" "idle"} (set (map :session (report/sessions {:all? true}))))))
    (testing "a directory others may write to is not read"
      (when (contains? (.supportedFileAttributeViews (java.nio.file.FileSystems/getDefault)) "posix")
        (java.nio.file.Files/setPosixFilePermissions (.toPath d) (java.nio.file.attribute.PosixFilePermissions/fromString "rwxrwxrwx"))
        (is (= [] (report/sessions)))))))

(deftest load!-leaves-the-loaded-code-alone
  ;; found in the security review: *err* was a plain Writer during load!, so code that printed a
  ;; stack trace to it failed under load! and not without it
  (let [f (source! "(ns demo.views)\n")]
    (is (= :ok (report/load! f #(do (.println ^java.io.PrintWriter *err* "x")
                                    (.printStackTrace (Exception. "shown") ^java.io.PrintWriter *err*)
                                    (.write ^java.io.Writer *err* (int 0x1F600))
                                    :ok))))
    (is (instance? java.io.PrintWriter (report/load! f (fn [] *err*))))
    (is (= :ok (report/load! f "not a map" (constantly :ok))) "odd options never fail a load")
    (is (every? #(= :loaded (:status %)) (filter #(= :load/finished (:type %)) (events))))))

(deftest only-compiler-warnings-are-kept
  (let [f (source! "(ns demo.views)\n")]
    (report/load! f #(binding [*out* *err*]
                       (println "Reflection warning, demo/views.clj:3:1 - call to method x can't be resolved.")
                       (println "WARNING: abs already refers to: #'clojure.core/abs in namespace: demo.views")
                       (println "app: warning, customer 42 has no address")))
    (is (= ["Reflection warning, demo/views.clj:3:1 - call to method x can't be resolved."
            "WARNING: abs already refers to: #'clojure.core/abs in namespace: demo.views"]
           (:warnings (last (events)))))))

(deftest a-to-without-a-session-sends-nothing
  (report/watching! {:loader "test"})
  (is (nil? (report/pointed! {:var "demo.views/x"} {:to "s1"})))
  (is (nil? (report/show! 1 {:to {:id "s1"}})))
  (is (string? (report/pointed! {:var "demo.views/x"} {:to {:session "s1"}})))
  (is (= 2 (:dropped (report/status)))))

(deftest the-api-returns-what-the-readme-says
  ;; README "API": the return values, with reporting working, broken and off. A reporting
  ;; problem never changes what the project's own function returns or throws.
  (let [f (source! "(ns demo.views)\n")
        boom (ex-info "app failure" {})
        id? #(boolean (and (string? %) (re-matches #"r[0-9a-f]{16}-\d+" %)))
        throws (fn [thunk] (try (thunk) :no-throw (catch Throwable t t)))
        calls (fn []
                {:watching (report/watching! {:loader "t"})
                 :load (report/load! f (constantly :app-value))
                 :load-throws (throws #(report/load! f (fn [] (throw boom))))
                 :loaded (report/loaded! f {:content "(ns demo.views)\n"})
                 :failed (report/failed! f boom {:content "(ns demo.views)\n"})
                 :batch (report/batch (constantly :batch-value))
                 :check (report/check! "tests" (constantly {:passed? true :summary "1 test"}))
                 :check-false (report/check! "tests" (constantly false))
                 :check-throws (throws #(report/check! "tests" (fn [] (throw boom))))
                 :pointed (report/pointed! {:var "demo.views/card"})
                 :show (report/show! {:a 1} {:label "x"})})]
    (testing "working"
      (let [r (calls)]
        (is (true? (:watching r)))
        (is (= :app-value (:load r)))
        (is (identical? boom (:load-throws r)))
        (is (id? (:loaded r)))
        (is (id? (:failed r)))
        (is (= :batch-value (:batch r)))
        (is (= {:passed? true :summary "1 test"} (:check r)))
        (is (false? (:check-false r)))
        (is (identical? boom (:check-throws r)))
        (is (id? (:pointed r)))
        (is (id? (:show r)))
        (is (= [:passed :failed :failed] (keep #(when (= :check/finished (:type %)) (:status %)) (events))))
        (is (map? (report/status)))
        (is (vector? (report/sessions)))
        (is (re-matches #"sha256:[0-9a-f]{64}" (report/content-hash "x")))))
    (testing "broken: nothing written, the project's values and exceptions unchanged"
      (reset! @#'formwork.report/runtime nil)
      (with-redefs-fn {#'formwork.report/base-dir (fn [] (io/file "/proc/1/formwork-not-here"))}
        (fn []
          (let [r (calls)]
            (is (= {:watching nil :load :app-value :loaded nil :failed nil :batch :batch-value
                    :check {:passed? true :summary "1 test"} :check-false false :pointed nil :show nil}
                   (dissoc r :load-throws :check-throws)))
            (is (identical? boom (:load-throws r)))
            (is (identical? boom (:check-throws r)))
            (is (pos? (:dropped (report/status))))))))
    (testing "off: the same, and not even an attempt"
      (reset! @#'formwork.report/runtime nil)
      (System/setProperty "formwork.report" "off")
      (try
        (let [r (calls)]
          (is (= :app-value (:load r)))
          (is (identical? boom (:load-throws r)))
          (is (every? nil? (map r [:watching :loaded :failed :pointed :show])))
          (is (zero? (:dropped (report/status)))))
        (finally (System/clearProperty "formwork.report"))))))

(deftest concurrent-reports-are-all-written-in-order
  (let [f (source! "(ns demo.views)\n")
        ids (->> (range 8)
                 (mapv (fn [t] (future (doall (for [i (range 25)]
                                                (if (even? i)
                                                  (report/loaded! f {:content (str "(ns demo.views) " t i)})
                                                  (report/show! [t i])))))))
                 (mapcat deref)
                 vec)
        es (events)]
    (is (= 200 (count ids) (count (set ids))))
    (is (every? some? ids))
    (is (= (range 1 201) (map :seq es)) "one sequence, no gaps, no line torn")
    (is (= (set ids) (set (map :id es))))))
