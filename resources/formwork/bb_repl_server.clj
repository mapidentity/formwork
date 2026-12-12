;; formwork's REPL server for Babashka projects, started as
;;   bb [--config <project>/bb.edn] bb_repl_server.clj <marker> --socket <state-dir> <idle-minutes> '<edn options>'
;; with the options {:root :paths :extra-deps} (see formwork.runtime).
;;
;; The same protocol and the same answers as repl_server.clj (the JVM one), so the client
;; does not need to know which one runs: one EDN request per connection, carrying the token
;; from <state-dir>/token; {:port :pid} is written to <state-dir>/repl.edn.
;;
;; Before every evaluation, project namespaces whose files changed are reloaded together with
;; the loaded namespaces that depend on them, in dependency order, each from a clean slate
;; (its vars unmapped first, except `defonce` state), so code that still calls a deleted
;; function fails as it would in a fresh process.
;;
;; Differences to the JVM server: Babashka cannot see thread CPU time, so a stalled
;; evaluation is stopped by the timeout only, and an error is described by its message and
;; the location Babashka reports (no project stack frames).
(require '[babashka.classpath :as cp]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def args (vec *command-line-args*))
(def opts (or (some-> (get args 4) edn/read-string) {}))
(def root (:root opts))

(when (seq (:extra-deps opts))
  ((requiring-resolve 'babashka.deps/add-deps) {:deps (:extra-deps opts)}))
(doseq [p (:paths opts)] (cp/add-classpath p))

;; ------------------------------------------------------------------ project source index

(defn- source-roots []
  (->> (str/split (cp/get-classpath) (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
       (remove str/blank?)
       (map io/file)
       (filter #(.isDirectory ^java.io.File %))))

(defn- ns-decl [^java.io.File file]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader file))]
      (loop []
        (let [form (read {:read-cond :allow :eof ::eof} r)]
          (cond (= ::eof form) nil
                (and (seq? form) (= 'ns (first form))) form
                :else (recur)))))
    (catch Throwable _ nil)))

(defn- lib-names [prefix spec]
  (let [qualify (fn [s] (if prefix (symbol (str prefix "." s)) s))]
    (cond (symbol? spec) [(qualify spec)]
          (and (vector? spec) (or (nil? (second spec)) (keyword? (second spec)))) [(qualify (first spec))]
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

(defn- scan []
  (into {}
        (for [^java.io.File dir (source-roots)
              ^java.io.File f (file-seq dir)
              :when (and (.isFile f) (re-find #"\.(clj|cljc|bb)$" (.getName f)))
              :let [decl (ns-decl f)]
              :when (and decl (symbol? (second decl)))]
          [(.getPath f) {:mtime (.lastModified f) :ns (second decl) :deps (decl-deps decl) :file f}])))

(def files (atom nil))

;; ------------------------------------------------------------------ reloading

(defn- relative [file]
  (let [f (str file)
        prefix (str root java.io.File/separator)]
    (if (and root (str/starts-with? f prefix)) (subs f (count prefix)) f)))

(defn- error-text [^Throwable t]
  (let [{:keys [file line column]} (ex-data t)
        cause (or (ex-cause t) t)]
    (str (or (ex-message t) (.getName (class cause)))
         (when (and (not (identical? cause t)) (ex-message cause) (not= (ex-message cause) (ex-message t)))
           (str " (" (.getName (class cause)) ": " (ex-message cause) ")"))
         (when (and line file (not= "NO_SOURCE_PATH" file))
           (str " (" (relative file) ":" line (when column (str ":" column)) ")")))))

(defn- defonce-names [^java.io.File f]
  (set (map (comp symbol second) (re-seq #"\(defonce\s+(?:\^\S+\s+)*([^\s\)]+)" (slurp f)))))

(defn- clean-slate! [ns-sym file]
  (when-let [n (find-ns ns-sym)]
    (let [keep (defonce-names file)]
      (doseq [[sym _] (ns-interns n) :when (not (keep sym))]
        (ns-unmap n sym)))))

(defn- topo-order [nses deps-of]
  (let [in-set (set nses) seen (volatile! #{}) out (volatile! [])
        visit (fn visit [n]
                (when-not (@seen n)
                  (vswap! seen conj n)
                  (run! visit (filter in-set (deps-of n)))
                  (vswap! out conj n)))]
    (run! visit (sort nses))
    @out))

(defn- fix-refers!
  "Namespaces outside the reloaded ones that :refer their vars still point at the old vars."
  [reloaded]
  (doseq [n (all-ns)
          :when (not (reloaded (ns-name n)))
          [sym v] (ns-refers n)
          :let [{v-ns :ns v-name :name} (meta v)]
          :when (and (var? v) v-ns (reloaded (ns-name v-ns)))]
    (let [fresh (ns-resolve (ns-name v-ns) v-name)]
      (when-not (identical? fresh v)
        (ns-unmap n sym)
        (when fresh
          (binding [*ns* n] (refer (ns-name v-ns) :only [v-name])))))))

(defn refresh! []
  (let [prev (or @files {})
        current (scan)
        changed (set (for [[path m] current :when (not= (:mtime m) (get-in prev [path :mtime]))] (:ns m)))
        by-ns (into {} (map (juxt :ns identity)) (vals current))
        deleted (remove by-ns (map :ns (vals prev)))
        _ (run! remove-ns deleted)
        changed (into changed (for [[n m] by-ns :when (some (set deleted) (:deps m))] n))
        deps-of (fn [n] (get-in by-ns [n :deps]))
        loaded? (fn [n] (some? (find-ns n)))
        dependents (fn [targets]
                     (loop [acc (set targets)]
                       (let [more (into acc (for [[n m] by-ns :when (some acc (:deps m))] n))]
                         (if (= more acc) acc (recur more)))))
        affected (if (nil? @files) [] (filter loaded? (dependents changed)))
        order (topo-order affected deps-of)
        failed (volatile! #{})
        errors (volatile! [])]
    (doseq [n order]
      (if (some @failed (deps-of n))
        (vswap! failed conj n)
        (try
          (clean-slate! n (get-in by-ns [n :file]))
          (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
            (require n :reload))
          (catch Throwable t
            (vswap! failed conj n)
            (vswap! errors conj {:ns n :message (error-text t)})))))
    (fix-refers! (set (remove @failed order)))
    (reset! files (into {} (for [[path m] current]
                             [path (if (@failed (:ns m)) (assoc m :mtime -1) m)])))
    {:reloaded (vec (remove @failed order)) :errors @errors}))

;; ------------------------------------------------------------------ evaluation

(defn- clip [s n]
  (let [s (str s)]
    (if (> (count s) n) (str (subs s 0 n) " …[" (- (count s) n) " more chars]") s)))

(defn- bounded-writer
  "Collects output; aborts the evaluation once more than `limit` characters were written."
  [^StringBuilder sb limit]
  (let [check! #(when (> (.length sb) limit)
                  (throw (ex-info "output limit exceeded" {::output-limit limit})))]
    (proxy [java.io.Writer] []
      (write
        ([x]
         (cond (integer? x) (.append sb (char x))
               (string? x) (.append sb ^String x)
               :else (.append sb (String. ^chars x)))
         (check!))
        ([x off len]
         (if (string? x)
           (.append sb ^String x (int off) (int (+ off len)))
           (.append sb ^chars x (int off) (int len)))
         (check!)))
      (flush [])
      (close []))))

(defn- output-limit? [^Throwable t]
  (some #(::output-limit (ex-data %)) (take-while some? (iterate ex-cause t))))

(defn- describe-error [^Throwable t]
  (let [root-cause (last (take-while some? (iterate ex-cause t)))
        data (some #(let [d (ex-data %)]
                      (when (and (seq d) (not (:type d)) (not (::output-limit d))) d))
                   (take-while some? (iterate ex-cause t)))]
    (cond-> {:message (error-text t) :class (.getName (class root-cause))}
      data (assoc :data (clip (binding [*print-length* 20 *print-level* 5] (pr-str data)) 600)))))

(defn- eval-code [code ns-sym {:keys [value-limit out-limit timeout-ms]
                               :or {value-limit 3000 out-limit 12000 timeout-ms 30000}}]
  (let [sb (StringBuilder.)
        out (bounded-writer sb out-limit)
        results (atom [])
        stopped (atom false)
        finished (promise)
        body (fn []
               (binding [*out* out
                         *err* out
                         *ns* (the-ns 'user)
                         *1 nil *2 nil *3 nil *e nil]
                 (try
                   (when-not (= 'user ns-sym)
                     (when-not (find-ns ns-sym) (require ns-sym))
                     (in-ns ns-sym))
                   (let [rdr (java.io.PushbackReader. (java.io.StringReader. code))]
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
                              {:error (if (output-limit? t)
                                        {:class "OutputLimit"
                                         :message (str "The code printed more than " out-limit " characters and was stopped. "
                                                       "Is it printing an infinite or very large sequence? Limit it, e.g. with (take 20 xs).")}
                                        (describe-error t))})))))
               (deliver finished true))
        thread (doto (Thread. ^Runnable body "repl-eval") (.setDaemon true) (.start))
        done? (deref finished timeout-ms false)
        stuck? (when-not done?
                 (reset! stopped true)
                 (.interrupt thread)
                 (let [ended? (deref finished 2000 false)]
                   (swap! results conj
                          {:error {:class "Timeout"
                                   :message (str "The evaluation was stopped after "
                                                 (format "%.0f" (/ timeout-ms 1000.0)) " s (timeout).")}})
                   (not ended?)))]
    (cond-> {:results @results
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

(defn- serve-socket [state-dir idle-minutes]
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

(prepare-user-ns!)
(let [[_ mode state-dir idle-minutes] args]
  (if (= "--socket" mode)
    (serve-socket state-dir (parse-long (or idle-minutes "30")))
    (binding [*out* *err*] (println "usage: bb_repl_server.clj <marker> --socket <state-dir> <idle-minutes> '<edn>'"))))
(System/exit 0)
