(ns formwork.report
  "Lets a project's own development tools tell an AI coding agent what they observed: which
   version of a file the project's loader loaded or failed to load, a check that ran in the
   running process, a place the developer points at, a value the developer shares.

   It writes EDN lines to files outside the project (the loop protocol, version 1:
   docs/loop-protocol.md in the formwork repository), which formwork's hooks read. It loads,
   watches and evaluates nothing, starts no thread and opens no port; it needs no agent, no
   formwork and no nREPL to work. It never throws into the caller, except that `load!` and
   `check!` rethrow the caller's own exception, unchanged.

   `FORMWORK_REPORT=off` (or the system property formwork.report=off) turns every call into a
   no-op. Runs on the JVM (Clojure 1.10 or later) and in Babashka. No dependencies."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption OpenOption StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def version
  "The formwork release this library is part of. The library has no version of its own: a
   project depends on it through formwork's release tag (report/README.md). Reports carry it as
   :producer :version; compatibility is the protocol version, :v, in every line."
  "0.6.0")

;; ------------------------------------------------------------------ limits (loop protocol §3, §6)

(def ^:private max-line 16384)
(def ^:private segment-bytes 262144)
(def ^:private max-value-chars 4000)
(def ^:private max-message 1000)
(def ^:private max-note 500)
(def ^:private max-label 80)
(def ^:private max-warnings 10)
(def ^:private max-warning 300)
(def ^:private default-ttl-s 600)

;; ------------------------------------------------------------------ small helpers

(defn- cut [s n]
  (when (some? s)
    (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s))))

(defn- env [k] (some-> (System/getenv k) not-empty))

(defn- off? []
  (or (= "off" (some-> (System/getProperty "formwork.report") str/trim str/lower-case))
      (= "off" (some-> (env "FORMWORK_REPORT") str/trim str/lower-case))))

(defn- posix? []
  (contains? (.supportedFileAttributeViews (java.nio.file.FileSystems/getDefault)) "posix"))

(defn- private-attrs [perms]
  (if (posix?)
    (into-array FileAttribute [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString perms))])
    (into-array FileAttribute [])))

(defn- hex [^bytes bs] (apply str (map #(format "%02x" (bit-and % 0xff)) bs)))

(defn content-hash
  "The loop protocol's content hash of a text (UTF-8) or of bytes: \"sha256:<hex>\"."
  [x]
  (let [^bytes bs (if (string? x) (.getBytes ^String x StandardCharsets/UTF_8) x)]
    (str "sha256:" (hex (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)))))

(defn- file-hash
  "The content hash of file `f`, or nil when it cannot be read."
  [^java.io.File f]
  (try (when (.isFile f) (content-hash (Files/readAllBytes (.toPath f))))
       (catch Throwable _ nil)))

;; ------------------------------------------------------------------ where reports go

(defn- base-dir
  "formwork's state directory, by the rule of formwork.state."
  ^java.io.File []
  (cond
    (env "FORMWORK_STATE_DIR") (io/file (env "FORMWORK_STATE_DIR"))
    (env "XDG_CACHE_HOME") (io/file (env "XDG_CACHE_HOME") "formwork")
    (and (str/starts-with? (str/lower-case (str (System/getProperty "os.name"))) "windows")
         (env "LOCALAPPDATA")) (io/file (env "LOCALAPPDATA") "formwork")
    :else (io/file (System/getProperty "user.home") ".cache" "formwork")))

(defn- private-dir!
  "Creates `dir` (mode 0700) when missing. Returns it when it is a directory this user owns and
   nobody else may write to, else throws: reports are never written where others could read or
   replace them."
  ^java.io.File [^java.io.File dir]
  ;; without POSIX permissions (Windows) nothing says who may read the reports: none are written
  (when-not (posix?) (throw (ex-info "no POSIX file permissions here; reports are not written" {})))
  (let [p (.toPath dir)]
    (when-not (.isDirectory dir)
      (let [parent (.getParentFile dir)]
        (when-not (.isDirectory parent)
          (Files/createDirectories (.toPath (.getParentFile parent)) (into-array FileAttribute []))
          ;; formwork's state directory, private as formwork.state creates it
          (try (Files/createDirectory (.toPath parent) (private-attrs "rwx------"))
               (catch java.nio.file.FileAlreadyExistsException _ nil))))
      (try (Files/createDirectory p (private-attrs "rwx------"))
           (catch java.nio.file.FileAlreadyExistsException _ nil)))
    (when (Files/isSymbolicLink p) (throw (ex-info (str dir " is a symbolic link") {})))
    (when (posix?)
      (let [owner (str (Files/getOwner p (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
            perms (PosixFilePermissions/toString
                   (Files/getPosixFilePermissions p (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))]
        (when-not (= owner (System/getProperty "user.name"))
          (throw (ex-info (str dir " belongs to " owner) {})))
        (when (or (= \w (nth perms 4)) (= \w (nth perms 7)))
          (throw (ex-info (str dir " can be written by others (" perms ")") {})))))
    dir))

(defn- loop-dir ^java.io.File [] (io/file (base-dir) "loop"))

;; ------------------------------------------------------------------ this runtime

(defonce ^:private lock
  ;; kept, like `runtime`, when this namespace is loaded again
  (Object.))

(defonce ^:private runtime
  ;; one per process: kept when this namespace is loaded again
  (atom nil))

(defn- canonical [f] (try (.getCanonicalPath (io/file f)) (catch Throwable _ (.getAbsolutePath (io/file f)))))

(defn- process-info []
  (let [h (java.lang.ProcessHandle/current)]
    {:pid (.pid h)
     :process-start (some-> (.startInstant (.info h)) (.orElse nil) str)}))

(defn- new-runtime []
  (let [id (str "r" (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16))]
    {:id id
     :seq 0
     :segment 0
     :last-load-seq 0
     :batches 0
     :written 0
     :dropped 0
     :last-error nil
     :header (merge {:v 1
                     :runtime id
                     :producer {:name "formwork-report" :version version}
                     :host (if (System/getProperty "babashka.version") :bb :jvm)
                     :root (canonical (System/getProperty "user.dir"))
                     :started-at (System/currentTimeMillis)}
                    (process-info))}))

(defn- rt [] (or @runtime (do (compare-and-set! runtime nil (new-runtime)) @runtime)))

(defn- edn-str
  "Prints `x` as EDN, unbounded: only for data this namespace built and bounded itself."
  [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false
            *print-namespace-maps* false *print-readably* true]
    (pr-str x)))

(defn- write-header! [^java.io.File dir header]
  (let [target (.toPath (io/file dir (str (:runtime header) ".runtime.edn")))
        tmp (Files/createTempFile (.toPath dir) (str "." (:runtime header)) ".tmp" (private-attrs "rw-------"))]
    (try
      (Files/write tmp (.getBytes ^String (edn-str header) StandardCharsets/UTF_8) (into-array OpenOption []))
      (Files/move tmp target (into-array java.nio.file.CopyOption [StandardCopyOption/REPLACE_EXISTING
                                                                    StandardCopyOption/ATOMIC_MOVE]))
      (finally (Files/deleteIfExists tmp)))))

(defn- segment-file ^java.io.File [dir id n] (io/file dir (str id "." n ".events")))

(defn- append! [^java.io.File f ^bytes bs]
  (let [p (.toPath f)]
    (when-not (.exists f)
      (try (Files/createFile p (private-attrs "rw-------"))
           (catch java.nio.file.FileAlreadyExistsException _ nil)))
    (with-open [ch (java.nio.channels.FileChannel/open
                    p (into-array OpenOption [StandardOpenOption/WRITE StandardOpenOption/APPEND]))]
      (let [buf (java.nio.ByteBuffer/wrap bs)]
        (while (.hasRemaining buf) (.write ch buf))))))

(defn- failed-report! [^Throwable e]
  (swap! runtime (fn [r] (when r (-> r (update :dropped inc) (assoc :last-error (cut (str (.getName (class e)) ": " (ex-message e)) 300)))))))

(defn- emit!
  "Writes one event of `type` with `body`. Returns its id, or nil when it was not written."
  [type body]
  (when-not (off?)
    (try
      (locking lock
        (let [r (rt)
              dir (private-dir! (loop-dir))
              _ (when (zero? (:seq r)) (write-header! dir (:header r)))
              s (inc (:seq r))
              id (str (:id r) "-" s)
              ;; the common keys first, for people reading the file
              line (str (edn-str (apply array-map (concat [:v 1 :id id :type type :runtime (:id r) :seq s
                                                           :at (System/currentTimeMillis)]
                                                          (mapcat identity body))))
                        "\n")
              bs (.getBytes line StandardCharsets/UTF_8)]
          (if (> (alength bs) max-line)
            (throw (ex-info (str "report too large (" (alength bs) " bytes)") {}))
            (let [seg (:segment r)
                  f (segment-file dir (:id r) seg)
                  rotate? (and (.exists f) (> (+ (.length f) (alength bs)) segment-bytes))
                  seg (if rotate? (inc seg) seg)]
              (when rotate?
                (Files/deleteIfExists (.toPath (segment-file dir (:id r) (dec (dec seg))))))
              (append! (segment-file dir (:id r) seg) bs)
              (swap! runtime assoc :seq s :segment seg :written (inc (:written r))
                     :last-load-seq (if (= type :load/finished) s (:last-load-seq r)))
              id))))
      (catch Throwable e (failed-report! e) nil))))

(defn status
  "Where this process reports, and whether that works: {:enabled? :dir :runtime :written
   :dropped :last-error}."
  []
  (let [r @runtime]
    {:enabled? (not (off?))
     :dir (str (loop-dir))
     :runtime (:id r)
     :written (or (:written r) 0)
     :dropped (or (:dropped r) 0)
     :last-error (:last-error r)}))

;; ------------------------------------------------------------------ watching

(defn watching!
  "The project's loader has started: it loads changed files by itself. formwork then waits
   briefly after an agent's edit of a file under `:paths` for this process's report.

     :loader  a name for it, e.g. \"dev.watcher\"
     :paths   the directories it watches, relative to the project root (default: all of it)
     :root    the project root, when it is not the process's working directory"
  ([] (watching! nil))
  ([{:keys [loader paths root]}]
   (when-not (off?)
     (try
       (locking lock
         (let [r (rt)
               dir (private-dir! (loop-dir))
               header (cond-> (assoc (:header r) :watching (cond-> {:since (System/currentTimeMillis)}
                                                              loader (assoc :loader (cut loader max-label))
                                                              (seq paths) (assoc :paths (vec (take 20 (map #(cut % 200) paths))))))
                        root (assoc :root (canonical root)))]
           (write-header! dir header)
           (swap! runtime assoc :header header)
           true))
       (catch Throwable e (failed-report! e) nil)))))

;; ------------------------------------------------------------------ loads

(def ^:dynamic ^:private *batch* nil)

(defn batch
  "Calls `f` and returns its value: every load reported during it belongs to one reload (a
   namespace and its dependents)."
  [f]
  (let [id (try (let [r (rt)] (str (:id r) "-b" (:batches (swap! runtime update :batches inc))))
                (catch Throwable _ nil))]
    (binding [*batch* id] (f))))

(defn- resolve-file ^java.io.File [path]
  (let [f (io/file path)
        f (if (.isAbsolute f) f (io/file (or (get-in @runtime [:header :root]) (System/getProperty "user.dir")) (str path)))]
    (io/file (canonical f))))

(defn- root-cause ^Throwable [^Throwable t]
  (loop [t t n 0] (if-let [c (and (< n 20) (.getCause t))] (recur c (inc n)) t)))

(defn- error-info
  "What a load failure says: class, the root cause's message, and the position the compiler or
   interpreter gives. No other ex-data: it may hold application values."
  [^Throwable t]
  (let [chain (take 20 (take-while some? (iterate #(.getCause ^Throwable %) t)))
        pos (some (fn [e]
                    (let [d (ex-data e)
                          line (or (:clojure.error/line d) (:line d))]
                      (when (integer? line)
                        (cond-> {:line line}
                          (integer? (or (:clojure.error/column d) (:column d))) (assoc :col (or (:clojure.error/column d) (:column d)))
                          (:clojure.error/phase d) (assoc :phase (name (:clojure.error/phase d)))))))
                  chain)]
    (merge {:class (.getName (class t))
            :message (cut (or (ex-message (root-cause t)) (ex-message t) (.getName (class (root-cause t)))) max-message)}
           pos)))

(defn- tee-writer
  "A PrintWriter (what *err* is) that passes everything on to `w` and keeps a bounded copy in
   `sb`. A failure to keep the copy never affects `w`, and code that prints to *err* during the
   load sees the same kind of writer it would without formwork."
  ^java.io.PrintWriter [^java.io.Writer w ^StringBuilder sb]
  (let [keep! (fn [s] (try (when (< (.length sb) 8192) (.append sb ^String s)) (catch Throwable _ nil)))]
    (java.io.PrintWriter.
     ^java.io.Writer
     (proxy [java.io.Writer] []
       (write
         ([x] (if (string? x)
                (do (.write w ^String x) (keep! x))
                (if (integer? x)
                  ;; Writer.write(int) writes the low 16 bits, whatever the int
                  (do (.write w (int x)) (keep! (str (char (bit-and (int x) 0xFFFF)))))
                  (do (.write w ^chars x) (keep! (String. ^chars x))))))
         ([x off len] (if (string? x)
                        (do (.write w ^String x (int off) (int len)) (keep! (subs x off (+ off len))))
                        (do (.write w ^chars x (int off) (int len)) (keep! (String. ^chars x (int off) (int len)))))))
       (flush [] (.flush w))
       (close [] nil))
     true)))

(defn- warnings
  "The compiler's warnings among what was printed to *err* during a load: Clojure's reflection,
   performance and boxed-math warnings, and its \"WARNING: …\" lines. Other output (the
   application's own logging) is not kept."
  [^StringBuilder sb]
  (try
    (->> (str/split-lines (str sb))
         (filter #(re-find #"^\s*(?:(?:Reflection|Performance|Boxed math) warning\b|WARNING:)" %))
         (take max-warnings)
         (mapv #(cut (str/trim %) max-warning))
         not-empty)
    (catch Throwable _ nil)))

(defn- report-load! [file {:keys [hash basis ns note]} ^Throwable ex ms sb]
  (try
    (emit! :load/finished
           (cond-> {:file (str file)
                    :basis basis
                    :status (if ex :failed :loaded)}
             hash (assoc :hash hash)
             ns (assoc :ns (cut ns 200))
             *batch* (assoc :batch *batch*)
             ms (assoc :ms ms)
             note (assoc :note (cut note max-note))
             (and sb (warnings sb)) (assoc :warnings (warnings sb))
             ex (assoc :error (error-info ex))))
    (catch Throwable e (failed-report! e) nil)))

(defn load!
  "Calls `f`, the project's own load of the file at `path`, and reports what it loaded: the
   content hash when the file held the same text before and after the load (else that the
   version is unknown), the outcome, the error's message and position, and the compiler
   warnings printed meanwhile (to *err*, which still gets them). Returns what `f` returns;
   rethrows what `f` throws, the same exception. A reporting problem never changes that.

     opts  {:ns \"demo.views\" :note \"…\"}"
  ([path f] (load! path nil f))
  ([path opts f]
   (if (off?)
     (f)
     (let [opts (when (map? opts) (select-keys opts [:ns :note]))
           file (try (resolve-file path) (catch Throwable _ nil))
           before (when file (file-hash file))
           t0 (System/nanoTime)
           sb (StringBuilder.)
           err (try (tee-writer *err* sb) (catch Throwable _ nil))
           finish! (fn [ex]
                     (when file
                       (let [after (file-hash file)
                             same? (and before (= before after))]
                         (report-load! file (merge opts {:hash (when same? before)
                                                         :basis (if same? :bracketed :unknown)})
                                       ex (quot (- (System/nanoTime) t0) 1000000) sb))))
           result (try
                    (if err (binding [*err* err] (f)) (f))
                    (catch Throwable ex
                      (finish! ex)
                      (throw ex)))]
       (finish! nil)
       result))))

(defn- explicit-version
  "{:hash :basis} from the text the loader read (`:content`) or its hash (`:hash`)."
  [{:keys [content hash]}]
  (cond
    (string? content) {:hash (content-hash content) :basis :exact}
    (bytes? content) {:hash (content-hash content) :basis :exact}
    (and (string? hash) (str/starts-with? hash "sha256:")) {:hash hash :basis :exact}
    :else {:basis :unknown}))

(defn loaded!
  "For a loader with its own instrumentation: the file at `path` loaded. Pass the text it read
   as `:content` (or its `content-hash` as `:hash`); without either, the report cannot say which
   version loaded, and formwork does not attribute it to anyone's edit.

     opts  {:content s :hash s :ns s :note s}"
  ([path] (loaded! path nil))
  ([path opts]
   (when-not (off?)
     (try (report-load! (resolve-file path) (merge (select-keys opts [:ns :note]) (explicit-version opts)) nil nil nil)
          (catch Throwable e (failed-report! e) nil)))))

(defn failed!
  "For a loader with its own instrumentation: loading the file at `path` threw `ex`. Options as
   for `loaded!`."
  ([path ex] (failed! path ex nil))
  ([path ex opts]
   (when-not (off?)
     (try (report-load! (resolve-file path) (merge (select-keys opts [:ns :note]) (explicit-version opts))
                        (if (instance? Throwable ex) ex (ex-info (str ex) {})) nil nil)
          (catch Throwable e (failed-report! e) nil)))))

;; ------------------------------------------------------------------ checks

(defn check!
  "Calls `f`, a behavioural check in the running process (e.g. the tests), and reports whether
   it passed. `f` returns true or false, or {:passed? bool :summary s}. Returns what `f`
   returns; rethrows what it throws (reported as failed)."
  [name f]
  (if (off?)
    (f)
    (let [after (or (:last-load-seq @runtime) 0)
          report! (fn [passed? summary]
                    (emit! :check/finished (cond-> {:name (cut name max-label)
                                                    :status (if passed? :passed :failed)
                                                    :after-seq after}
                                             summary (assoc :summary (cut summary 300)))))
          result (try (f)
                      (catch Throwable ex
                        (report! false (str (.getName (class ex)) ": " (ex-message ex)))
                        (throw ex)))]
      (try (if (map? result)
             (report! (boolean (:passed? result)) (:summary result))
             (report! (boolean result) nil))
           (catch Throwable e (failed-report! e)))
      result)))

;; ------------------------------------------------------------------ addresses and values

(def ^:private known-facets #{:file :ns :var :element :trace :db :value})

(defn- bounded-edn
  "`x` reduced to plain, bounded EDN: strings ≤ 200 characters, at most 20 entries per
   collection, 4 levels deep; anything else as a cut string."
  [x depth]
  (cond
    (or (nil? x) (boolean? x) (keyword? x) (symbol? x)) x
    (integer? x) x
    (number? x) (double x)
    (string? x) (cut x 200)
    (>= depth 4) "…"
    (map? x) (into {} (for [[k v] (take 20 x)
                            :when (or (keyword? k) (string? k) (symbol? k))]
                        [k (bounded-edn v (inc depth))]))
    (coll? x) (mapv #(bounded-edn % (inc depth)) (take 20 x))
    :else (cut (str x) 200)))

(defn- bounded-address
  "A bounded address (loop protocol §4), or nil when it names nothing formwork knows."
  [a]
  (when (map? a)
    (let [a (into {} (for [[k v] a
                           :when (or (known-facets k) (and (keyword? k) (namespace k)))]
                       [k (bounded-edn v 0)]))
          file (:file a)
          a (if (and (map? file) (string? (:path file)))
              (let [f (io/file (:path file))
                    abs (if (.isAbsolute f) f (io/file (or (get-in (rt) [:header :root]) (System/getProperty "user.dir")) (:path file)))]
                (assoc-in a [:file :path] (if (.exists abs) (canonical abs) (:path file))))
              (dissoc a :file))]
      (when (some known-facets (keys a)) a))))

;; ------------------------------------------------------------------ agent sessions

(def ^:private abandoned-ms (* 2 60 60 1000))
(def ^:private session-keys [:session :harness :label :root :started-at :active-at :ended-at])

(defn- private-path?
  "Is `f` a regular file (or with `dir?` a directory), not a link, of this user, that nobody
   else may write to?"
  [^java.io.File f dir?]
  (try
    (let [p (.toPath f)
          nofollow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
      (and (not (Files/isSymbolicLink p))
           (if dir? (Files/isDirectory p nofollow) (Files/isRegularFile p nofollow))
           (or (not (posix?))
               (and (= (str (Files/getOwner p nofollow)) (System/getProperty "user.name"))
                    (let [perms (PosixFilePermissions/toString (Files/getPosixFilePermissions p nofollow))]
                      (not (or (= \w (nth perms 4)) (= \w (nth perms 7)))))))))
    (catch Throwable _ false)))

(defn- read-session-file [^java.io.File f]
  (try
    (when (and (private-path? f false) (<= (.length f) 16384))
      (let [e (edn/read-string {:eof nil :default (fn [_ _] nil)} (slurp f))]
        (when (and (map? e) (= 1 (:v e)) (string? (:session e)) (string? (:root e)) (integer? (:active-at e)))
          (select-keys e session-keys))))
    (catch Throwable _ nil)))

(defn- related?
  "The same directory, or one inside the other (a monorepo root and its module)."
  [a b]
  (let [pa (.toPath (io/file (canonical a))) pb (.toPath (io/file (canonical b)))]
    (or (.startsWith pa pb) (.startsWith pb pa))))

(defn sessions
  "The agent sessions working on this process's project (its directory, or one inside or around
   it), as formwork's hooks note them (loop protocol §8), the most recently active first:

     [{:session \"…\" :harness \"claude-code\" :label \"…\" :root \"/…\" :started-at ms :active-at ms}]

   A session is noted at its start and at each message and stop of its agent; :label comes from
   FORMWORK_SESSION_LABEL where the agent runs, or Pi's session name. Ended sessions and those
   without a message or stop for two hours are left out, as formwork no longer counts them
   (`{:all? true}` lists them too, with :ended-at when ended). Never throws: [] when nothing is
   known."
  ([] (sessions nil))
  ([{:keys [all?]}]
   (try
     (let [d (io/file (loop-dir) "sessions")
           root (get-in (rt) [:header :root])
           now (System/currentTimeMillis)]
       (if-not (private-path? d true)
         []
         (->> (.listFiles d)
              (filter #(str/ends-with? (.getName ^java.io.File %) ".edn"))
              (take 500)
              (keep read-session-file)
              (filter #(related? root (:root %)))
              (filter #(or all? (and (nil? (:ended-at %)) (>= (:active-at %) (- now abandoned-ms)))))
              (sort-by :active-at >)
              vec)))
     (catch Throwable _ []))))

(defn- target [to]
  (when (and (map? to) (string? (:session to))) {:session (cut (:session to) 200)}))

(defn- bad-target!
  "A :to that names no session in the form {:session \"…\"}: what was meant for one session is
   not sent to whichever agent happens to be there. Counted as dropped; true when so."
  [to]
  (when (and (some? to) (nil? (target to)))
    (failed-report! (ex-info ":to must be {:session \"…\"}" {}))
    true))

(defn- expires [ttl-s]
  (+ (System/currentTimeMillis) (* 1000 (long (min 3600 (max 1 (or ttl-s default-ttl-s)))))))

(defn pointed!
  "The developer points at something: `address` is a map of facets (loop protocol §4), e.g.
   {:file {:path \"src/demo/views.clj\" :line 12 :col 5} :var \"demo.views/recipe-card\"}.
   It is attached to the developer's next message to one agent session. Without :to, that is
   the only session working on this project (`sessions`); when more than one may have been
   meant, formwork delivers it to none and tells the developer, so a tool that can should let
   the developer choose and pass :to. Returns the event id, or nil when nothing was reported
   (no known facet, or reporting is off or failed).

     opts  {:via \"inspector\"           which tool made it
            :to {:session \"…\"}          only this agent session may receive it (a :to of
                                         any other shape: not sent at all)
            :ttl-s 600}                  not delivered after this many seconds (at most 3600)"
  ([address] (pointed! address nil))
  ([address {:keys [via to ttl-s]}]
   (when-not (off?)
     (try
       (when-let [a (when-not (bad-target! to) (bounded-address address))]
         (emit! :pointer/created (cond-> {:address a :expires-at (expires ttl-s)}
                                   via (assoc :via (cut via max-label))
                                   (target to) (assoc :to (target to)))))
       (catch Throwable e (failed-report! e) nil)))))

(defn- budget-writer
  "A writer that keeps at most `n` characters, then throws ::full; it also notes when the
   printer elided something (print-length's \"...\", print-level's \"#\")."
  [^StringBuilder sb n elided]
  (let [add! (fn [^String s]
               (when (or (= "..." s) (= "#" s)) (reset! elided true))
               (if (> (+ (.length sb) (.length s)) n)
                 (do (.append sb s 0 (max 0 (- n (.length sb))))
                     (throw (ex-info "full" {::full true})))
                 (.append sb s)))]
    (proxy [java.io.Writer] []
      (write
        ([x] (add! (cond (string? x) x (integer? x) (str (char x)) :else (String. ^chars x))))
        ([x off len] (add! (if (string? x) (subs x off (+ off len)) (String. ^chars x (int off) (int len))))))
      (flush [] nil)
      (close [] nil))))

(defn- print-bounded
  "{:text s :truncated? bool}: `v` printed as EDN with at most 50 items per collection, 6
   levels and `max-value-chars` characters. A lazy sequence is realized only as far as printed;
   a pending future, promise or delay is not waited for."
  [v]
  (let [sb (StringBuilder.)
        elided (atom false)
        w (budget-writer sb max-value-chars elided)
        cut? (try
               (binding [*out* w *print-length* 50 *print-level* 6 *print-meta* false
                         *print-dup* false *print-readably* true *print-namespace-maps* false]
                 (pr v))
               false
               (catch clojure.lang.ExceptionInfo e
                 (if (::full (ex-data e)) true (throw e))))]
    {:text (str sb (when cut? " …")) :truncated? (boolean (or cut? @elided))}))

(defn show!
  "The developer shares a value with the agent, deliberately: it is printed (bounded) and
   attached to the developer's next message. Whatever it holds reaches the agent and its model
   provider. Returns the event id, or nil.

     opts  {:label \"cart\"   :address {…}   :to {:session \"…\"}   :ttl-s 600}"
  ([value] (show! value nil))
  ([value {:keys [label to ttl-s] :as opts}]
   (when-not (or (off?) (bad-target! to))
     (try
       (let [{:keys [text truncated?]} (try (print-bounded value)
                                            (catch Throwable e
                                              {:text (str "#unprintable " (pr-str (.getName (class value))) " ; "
                                                          (cut (ex-message e) 200))
                                               :truncated? true}))]
         (emit! :value/shared (cond-> {:value text
                                       :truncated? truncated?
                                       :class (if (nil? value) "nil" (.getName (class value)))
                                       :expires-at (expires ttl-s)}
                                label (assoc :label (cut label max-label))
                                (bounded-address (:address opts)) (assoc :address (bounded-address (:address opts)))
                                (target to) (assoc :to (target to)))))
       (catch Throwable e (failed-report! e) nil)))))
