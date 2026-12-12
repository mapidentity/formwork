;; formwork REPL server — runs inside the project's JVM, started by `formwork eval` as
;;   java -cp <project classpath> clojure.main repl_server.clj <marker> --socket <state-dir> <idle-minutes>
;;
;; Protocol: one connection per request on a loopback port; one EDN request line (carrying the
;; token from <state-dir>/token), one EDN response line. Requests are read as EDN, never with
;; the Clojure reader (no `#=` evaluation before the token is checked).
;; No dependencies beyond Clojure itself, so it works with any project classpath.
;;
;; What it does beyond a plain REPL:
;;   * before every evaluation it reloads project namespaces whose files changed, together
;;     with the loaded namespaces that depend on them, in dependency order;
;;   * a reloaded namespace starts from a clean slate (its vars are unmapped first, except
;;     `defonce` state), so code that still calls a deleted or renamed function fails to
;;     compile exactly as it would in a fresh JVM, instead of silently using the stale var;
;;   * errors come back as the short clojure.main message plus project stack frames.
(ns formwork.repl-server
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.main :as main]
            [clojure.string :as str]))

(load-file (str (.getParent (java.io.File. ^String *file*)) "/hang.clj"))


;; ------------------------------------------------------------------ project source index

(defn- source-roots []
  (->> (str/split (System/getProperty "java.class.path")
                  (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
       (map io/file)
       (filter #(.isDirectory ^java.io.File %))))

(defn- ns-decl [^java.io.File file]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader file))]
      (binding [*read-eval* false]
        (loop []
          (let [form (read {:read-cond :allow :eof ::eof} r)]
            (cond (= ::eof form) nil
                  (and (seq? form) (= 'ns (first form))) form
                  :else (recur))))))
    (catch Throwable _ nil)))

(defn- libspec? [x]
  (or (symbol? x)
      (and (vector? x) (or (nil? (second x)) (keyword? (second x))))))

(defn- lib-names [prefix spec]
  (let [qualify (fn [s] (if prefix (symbol (str prefix "." s)) s))]
    (cond (symbol? spec) [(qualify spec)]
          (libspec? spec) [(qualify (first spec))]
          (and (sequential? spec) (symbol? (first spec)))
          (mapcat #(lib-names (qualify (first spec)) %) (rest spec))
          :else [])))

(defn- decl-deps [decl]
  (set (for [clause decl
             :when (and (seq? clause) (#{:require :use} (first clause)))
             spec (rest clause)
             :when (not (keyword? spec))
             n (lib-names nil spec)]
         n)))

(defn- scan
  "Index of project source files: {path {:mtime m :ns sym :deps #{sym}}}."
  []
  (into {}
        (for [^java.io.File root (source-roots)
              ^java.io.File f (file-seq root)
              :when (and (.isFile f) (re-find #"\.cljc?$" (.getName f)))
              :let [decl (ns-decl f)]
              :when (and decl (symbol? (second decl)))]
          [(.getPath f) {:mtime (.lastModified f) :ns (second decl) :deps (decl-deps decl)
                         :file f}])))

(defonce files (atom nil))

;; ------------------------------------------------------------------ reloading

(defn- defonce-names [^java.io.File f]
  (set (map (comp symbol second)
            (re-seq #"\(defonce\s+(?:\^\S+\s+)*([^\s\)]+)" (slurp f)))))

(defn- clean-slate!
  "Unmaps everything a namespace defines (except defonce state) so that reloading it cannot
   leave definitions behind that no longer exist in the source."
  [ns-sym file]
  (when-let [n (find-ns ns-sym)]
    (let [keep (defonce-names file)]
      (doseq [[sym _] (ns-interns n)
              :when (not (keep sym))]
        (ns-unmap n sym)))))

(defn- error-text [^Throwable t]
  (-> t Throwable->map main/ex-triage main/ex-str str/trim))

(defn- topo-order [nses deps-of]
  (let [in-set (set nses)
        seen (volatile! #{})
        out (volatile! [])
        visit (fn visit [n]
                (when-not (@seen n)
                  (vswap! seen conj n)
                  (run! visit (filter in-set (deps-of n)))
                  (vswap! out conj n)))]
    (run! visit (sort nses))
    @out))

(defn- fix-refers!
  "Other namespaces (the REPL's own) that :refer vars of a reloaded namespace still point at
   the old var objects; re-point them."
  [reloaded]
  (doseq [n (all-ns)
          :when (not (reloaded (ns-name n)))
          [sym v] (ns-refers n)
          :when (and (var? v) (reloaded (some-> ^clojure.lang.Var v .ns ns-name)))]
    (let [fresh (ns-resolve (.ns ^clojure.lang.Var v) (.sym ^clojure.lang.Var v))]
      (when-not (identical? fresh v)
        (ns-unmap n sym)
        (when fresh (.refer ^clojure.lang.Namespace n sym fresh))))))

(defn refresh!
  "Reloads changed project namespaces and their loaded dependents.
   Returns {:reloaded [ns] :errors [{:ns :message}]}."
  []
  (let [prev (or @files {})
        current (scan)
        changed (set (for [[path m] current
                           :when (not= (:mtime m) (get-in prev [path :mtime]))]
                       (:ns m)))
        by-ns (into {} (map (juxt :ns identity)) (vals current))
        ;; namespaces whose file disappeared: forget them, and treat whoever requires them as changed
        deleted (remove by-ns (map :ns (vals prev)))
        _ (doseq [n deleted]
            (remove-ns n)
            (dosync (alter @#'clojure.core/*loaded-libs* disj n)))
        changed (into changed (for [[n m] by-ns :when (some (set deleted) (:deps m))] n))
        deps-of (fn [n] (get-in by-ns [n :deps]))
        loaded (loaded-libs)
        dependents (fn [targets]
                     (loop [acc (set targets)]
                       (let [more (into acc (for [[n m] by-ns
                                                  :when (some acc (:deps m))]
                                              n))]
                         (if (= more acc) acc (recur more)))))
        affected (if (nil? @files)
                   []                                   ; first scan: nothing is stale yet
                   (filter loaded (dependents changed)))
        order (topo-order affected deps-of)
        failed (volatile! #{})
        errors (volatile! [])]
    (doseq [n order]
      (if (some @failed (deps-of n))
        (vswap! failed conj n)                          ; do not load on top of a broken dependency
        (try
          (clean-slate! n (get-in by-ns [n :file]))
          (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
            (require n :reload))
          (catch Throwable t
            (vswap! failed conj n)
            (vswap! errors conj {:ns n :message (error-text t)})))))
    (fix-refers! (set (remove @failed order)))
    ;; a namespace that failed to load stays "changed" so the next refresh retries it
    (reset! files (into {} (for [[path m] current]
                             [path (if (@failed (:ns m)) (assoc m :mtime -1) m)])))
    {:reloaded (vec (remove @failed order)) :errors @errors}))

;; ------------------------------------------------------------------ evaluation

(defn- clip [s n]
  (let [s (str s)]
    (if (> (count s) n)
      (str (subs s 0 n) " …[" (- (count s) n) " more chars]")
      s)))

(defn- project-frames [^Throwable t]
  (let [root (loop [t t] (if-let [c (.getCause t)] (recur c) t))]
    (->> (.getStackTrace root)
         (keep (fn [^StackTraceElement el]
                 (let [cls (.getClassName el)
                       file (.getFileName el)]
                   (when (and file (re-find #"\.cljc?$" file)
                              (not (re-find #"^(clojure\.|java\.|formwork\.repl_server|user\$eval)" cls)))
                     (let [[n f] (str/split (main/demunge cls) #"/" 2)
                           f (some-> f (str/replace #"--\d+" "") (str/replace #"/.*$" ""))]
                       (str n (when f (str "/" f)) " (" file ":" (.getLineNumber el) ")"))))))
         dedupe
         (take 6)
         vec)))

(defn- describe-error [^Throwable t]
  (let [root (loop [t t] (if-let [c (.getCause t)] (recur c) t))
        data (some ex-data (take-while some? (iterate #(.getCause ^Throwable %) t)))]
    (cond-> {:message (error-text t)
             :class (.getName (class root))}
      ;; compiler location data only repeats what the message says
      (and (seq data) (not (every? #(= "clojure.error" (namespace %)) (filter keyword? (keys data)))))
      (assoc :data (clip (binding [*print-length* 20 *print-level* 5] (pr-str data)) 600))
      (seq (project-frames t)) (assoc :frames (project-frames t)))))

(defn- bounded-writer
  "A writer that collects output and aborts the evaluation once more than `limit` characters
   have been written (printing an infinite lazy sequence would otherwise never return)."
  ^java.io.Writer [^StringBuilder sb limit]
  (proxy [java.io.Writer] []
    (write
      ([x]
       (cond (integer? x) (.append sb (char x))
             (string? x) (.append sb ^String x)
             :else (.append sb (String. ^chars x)))
       (when (> (.length sb) limit)
         (throw (ex-info "output limit exceeded" {::output-limit limit}))))
      ([x off len]
       (if (string? x)
         (.append sb ^String x (int off) (int (+ off len)))
         (.append sb ^chars x (int off) (int len)))
       (when (> (.length sb) limit)
         (throw (ex-info "output limit exceeded" {::output-limit limit})))))
    (flush [])
    (close [])))

(defn- output-limit-error [^Throwable t]
  (loop [t t]
    (cond (nil? t) nil
          (::output-limit (ex-data t)) t
          :else (recur (.getCause t)))))

(defn- eval-code
  "Reads and evaluates every form of `code` in namespace `ns-sym` (loading it first when
   needed); stops at the first error.

   Evaluation runs with the default printer settings, so that code under test which prints
   or serializes data behaves exactly as it does outside the REPL; only the echo of each
   result value is abbreviated (*print-length* 100, *print-level* 10). Output is collected
   up to `out-limit` characters; exceeding it aborts the evaluation.

   The code runs on its own thread, watched from here: when it is still running after
   `timeout-ms`, or when it waits for something that cannot happen any more (see hang.clj),
   it is interrupted and the result says where it was. Only a thread that ignores the
   interrupt - a busy loop - leaves the JVM unusable; the response then carries :stuck true
   and the client restarts the JVM."
  [code ns-sym {:keys [value-limit out-limit timeout-ms stall-ms]
                :or {value-limit 3000 out-limit 12000 timeout-ms 30000 stall-ms 15000}}]
  (let [sb (StringBuilder.)
        out (bounded-writer sb out-limit)
        results (atom [])
        stopped (atom false)
        finished (promise)
        body (fn []
               (binding [*out* out
                         *err* out
                         *ns* (the-ns 'user)
                         *in* (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. ""))
                         *file* "REPL"
                         *source-path* "REPL"
                         *print-length* *print-length*
                         *print-level* *print-level*
                         *1 nil *2 nil *3 nil *e nil]
                 (try
                   (when-not (= 'user ns-sym)
                     (when-not (contains? (loaded-libs) ns-sym) (require ns-sym))
                     (in-ns ns-sym))
                   (let [rdr (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. code))]
                     (loop []
                       (let [form (read {:read-cond :allow :eof ::eof} rdr)]
                         (when-not (= ::eof form)
                           (let [v (eval form)
                                 printed (binding [*print-length* (or *print-length* 100)
                                                   *print-level* (or *print-level* 10)]
                                           (pr-str v))]
                             (set! *3 *2) (set! *2 *1) (set! *1 v)
                             (swap! results conj {:value (clip printed value-limit)}))
                           (recur)))))
                   (catch Throwable t
                     (when-not @stopped
                       (swap! results conj
                              {:error (if (output-limit-error t)
                                        {:class "OutputLimit"
                                         :message (str "The code printed more than " out-limit " characters and was stopped. "
                                                       "Is it printing an infinite or very large sequence? Limit it, e.g. with (take 20 xs).")}
                                        (describe-error t))})))))
               (deliver finished true))
        thread (doto (Thread. ^Runnable body "repl-eval") (.setDaemon true) (.start))
        stop (formwork.hang/watch {:await (fn [ms] (deref finished ms false))
                                   :thread (constantly thread)
                                   :stall-ms stall-ms
                                   :deadline-ms timeout-ms
                                   :poll-ms 250})
        stuck? (when stop
                 (let [where (formwork.hang/report)
                       secs (format "%.0f" (/ (:after-ms stop) 1000.0))]
                   (reset! stopped true)
                   (.interrupt thread)
                   (let [ended? (deref finished 2000 false)]
                     (swap! results conj
                            {:error {:class (if (= :stalled (:reason stop)) "Stalled" "Timeout")
                                     :message (str (if (= :stalled (:reason stop))
                                                     (str "The evaluation was stopped after " secs " s: it waits for something that never"
                                                          " happens - nothing in the JVM has used the CPU for "
                                                          (quot stall-ms 1000) " s.")
                                                     (str "The evaluation was stopped after " secs " s (timeout)."))
                                                   (when where (str "\nThreads inside project code:\n" where)))}})
                     (not ended?))))]
    (cond-> {:results @results
             ;; after a runaway print, a short sample of the output is enough
             :out (clip (try (str sb) (catch Throwable _ ""))
                        (if (= "OutputLimit" (:class (:error (peek @results)))) 600 6000))}
      stuck? (assoc :stuck true))))

(defn- handle [{:keys [op code ns] :as req}]
  (case op
    :eval (let [refresh (refresh!)]
            (assoc (eval-code code (symbol (or ns "user")) req) :refresh refresh))
    :refresh {:refresh (refresh!)}
    :ping {:pong true}
    {:error (str "unknown op " op)}))

(defn- prepare-user-ns! []
  (binding [*ns* (create-ns 'user)]
    (refer-clojure)
    (require '[clojure.repl :refer [doc source dir apropos find-doc pst]]
             '[clojure.pprint :refer [pprint]]))
  (refresh!))

(defn- serve-socket
  "Daemon mode for command-line clients: listens on a loopback port and answers one request
   per connection. `state-dir` holds `token` (written by the client, readable only by the
   user; every request must carry it) and receives `repl.edn` {:port :pid}. The JVM exits
   after `idle-minutes` without a request."
  [state-dir idle-minutes]
  (let [token (str/trim (slurp (io/file state-dir "token")))
        server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getLoopbackAddress))
        last-used (atom (System/currentTimeMillis))]
    (doto (Thread. ^Runnable
                   (fn []
                     (loop []
                       (Thread/sleep 15000)
                       (when (> (- (System/currentTimeMillis) @last-used) (* idle-minutes 60000))
                         (System/exit 0))
                       (recur))))
      (.setDaemon true)
      (.start))
    (spit (io/file state-dir "repl.edn")
          (pr-str {:port (.getLocalPort server) :pid (.pid (java.lang.ProcessHandle/current))}))
    (loop []
      (with-open [sock (.accept server)]
        (reset! last-used (System/currentTimeMillis))
        (.setSoTimeout sock 10000)                    ; a client that sends nothing cannot block the server
        (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock) "UTF-8"))
              out (java.io.PrintWriter. (java.io.OutputStreamWriter. (.getOutputStream sock) "UTF-8") true)
              req (try (edn/read-string (.readLine in)) (catch Throwable _ nil))
              resp (cond
                     (not (map? req)) {:fatal "malformed request"}
                     (not= token (:token req)) {:fatal "wrong token"}
                     :else (try (handle req) (catch Throwable t {:fatal (error-text t)})))]
          (.println out (binding [*print-length* nil *print-level* nil] (pr-str resp))))
        (reset! last-used (System/currentTimeMillis)))
      (recur))))

(defn -main []
  (prepare-user-ns!)
  (let [[_ mode state-dir idle-minutes] *command-line-args*]
    (if (= "--socket" mode)
      (serve-socket state-dir (parse-long (or idle-minutes "30")))
      (binding [*out* *err*] (println "usage: repl_server.clj <marker> --socket <state-dir> <idle-minutes>"))))
  (shutdown-agents)
  (System/exit 0))

(-main)
