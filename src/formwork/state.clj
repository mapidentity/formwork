(ns formwork.state
  "What formwork remembers about a project, and how it is kept.

   One directory per project (module) root under the state base directory:
   $FORMWORK_STATE_DIR, else $XDG_CACHE_HOME/formwork, else ~/.cache/formwork (on Windows
   %LOCALAPPDATA%\\formwork). Nothing is written into the project.

     * Every file is written atomically (a temporary file renamed over it), so a process that
       is killed half-way leaves the previous version, never a torn one; a file that does not
       read is treated as absent.
     * Read-modify-write sequences run under a per-project lock (`with-lock`), so concurrent
       formwork processes (parallel tool calls, two sessions) do not lose each other's updates.
     * The directories are created readable only by the user (they hold copies of source text).
     * File texts are kept once per content (`put-blob!`, named by their SHA-1).
     * State is a cache: when it cannot be written (a read-only home, a full disk) formwork goes
       on without it, with less precise deltas, and `formwork doctor` says so."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [formwork.files :as files]))

(defn file-url->path
  "The path a `file:` URL names, or nil when `url` is not a file URL. Percent escapes are
   decoded, so spaces and non-ASCII characters in the checkout path come back as themselves;
   `file:/...`, `file:///...`, UNC `file://host/share` and Windows drive paths
   (`file:/C:/...`, with `windows?` true) are understood."
  ([url] (file-url->path url (fs/windows?)))
  ([url windows?]
   (when-let [s (some-> url str)]
     (when (str/starts-with? s "file:")
       (try
         (let [uri (try (java.net.URI. s) (catch Exception _ nil))
               {:keys [path authority]} (if uri
                                          {:path (.getPath uri) :authority (.getAuthority uri)}
                                          (let [u (java.net.URL. s)]
                                            {:path (.getPath u) :authority (.getAuthority u)}))
               path (cond
                      (str/blank? path) nil
                      (and authority (not (str/blank? authority)) (not= "localhost" authority))
                      (str "//" authority path)
                      (and windows? (re-matches #"/[A-Za-z]:.*" path)) (subs path 1)
                      :else path)]
           (when path (fs/path path)))
         (catch Exception _ nil))))))

(defn checkout-dir-from-resource-url
  "The checkout root named by a `file:` URL of `resources/formwork/VERSION`, or nil when the
   URL does not name that resource. Percent escapes in the path are decoded."
  ([url] (checkout-dir-from-resource-url url (fs/windows?)))
  ([url windows?]
   (when-let [p (some-> (file-url->path url windows?) fs/normalize)]
     (when (and (= "VERSION" (str (fs/file-name p)))
                (= "formwork" (str (fs/file-name (fs/parent p))))
                (= "resources" (str (fs/file-name (fs/parent (fs/parent p))))))
       (let [root (fs/parent (fs/parent (fs/parent p)))]
         (try (fs/canonicalize root)
              (catch Exception _ (fs/absolutize root))))))))

(defn installation-dir
  "The root directory of the formwork checkout this process runs from as a path, or nil when
   unknown. Babashka tells us its config file; Jolt has the resource URL of the checkout's
   sources."
  []
  (or (some-> (System/getProperty "babashka.config") fs/parent)
      (some-> (io/resource "formwork/VERSION") checkout-dir-from-resource-url)))

(defn base-dir []
  (str (or (some-> (System/getenv "FORMWORK_STATE_DIR") not-empty)
           (some-> (System/getenv "XDG_CACHE_HOME") not-empty (fs/path "formwork"))
           (when (fs/windows?) (some-> (System/getenv "LOCALAPPDATA") not-empty (fs/path "formwork")))
           (fs/path (System/getProperty "user.home") ".cache" "formwork"))))

(defn project-dir
  "The state directory of a project root (not created here)."
  [project-root]
  (str (fs/path (base-dir) (str (fs/file-name project-root) "-" (subs (files/sha1 (str project-root)) 0 12)))))

(defn- create-private-dirs! [dir]
  (when-not (fs/directory? dir)
    (fs/create-dirs dir)
    (when files/posix?
      (try (fs/set-posix-file-permissions dir "rwx------") (catch Exception _ nil))))
  dir)

(defn private-dir!
  "Directory `name` under the state base directory, created private to the user when needed;
   nil when it cannot be created. Not a project's: for work of formwork's own (a formatter
   program runs there, away from every project's files)."
  [name]
  (try
    (create-private-dirs! (base-dir))
    (create-private-dirs! (str (fs/path (base-dir) name)))
    (catch Exception _ nil)))

(defn ensure-dir!
  "The project's state directory, created when needed (base directory included, both private
   to the user). nil when it cannot be created."
  [project-root]
  (try
    (create-private-dirs! (base-dir))
    (create-private-dirs! (project-dir project-root))
    (catch Exception _ nil)))

(defn file
  "Path of state file `name` of a project (the directory may not exist yet)."
  [project-root name]
  (str (fs/path (project-dir project-root) name)))

(defn write!
  "Writes `text` to state file `f` atomically. Returns true, or false when it could not be
   written (the caller goes on without it)."
  [f text]
  (try
    (let [dir (fs/parent (fs/path f))
          _ (fs/create-dirs dir)
          tmp (fs/create-temp-file {:dir dir :prefix (str "." (fs/file-name f) ".") :suffix ".tmp"})]
      (try
        (spit (str tmp) text)
        (fs/move tmp f {:replace-existing true :atomic-move true})
        true
        (catch Exception e
          (fs/delete-if-exists tmp)
          (throw e))))
    (catch Exception _ false)))

(defn read-edn
  "The data in state file `f`, or nil when it is missing or does not read."
  [f]
  (try (when (fs/regular-file? f) (edn/read-string {:default (fn [_ v] v)} (slurp (str f))))
       (catch Exception _ nil)))

(defn write-edn! [f data]
  (write! f (binding [*print-length* nil *print-level* nil] (pr-str data))))

;; ------------------------------------------------------------------ lock

(def ^:private ^:dynamic *held* #{})

(def ^:private lock-wait-ms
  "How long a process waits for another one's read-modify-write before going on without the
   lock (a hung process must not hang every hook after it)."
  20000)

(defn call-with-lock
  "Calls `f` while holding the project's lock (reentrant within a thread). When the lock file
   cannot be created or the lock is not free within `lock-wait-ms`, `f` runs anyway."
  [project-root f]
  (if (contains? *held* project-root)
    (f)
    (let [ch (try
               (when (ensure-dir! project-root)
                 (java.nio.channels.FileChannel/open
                  (fs/path (file project-root "lock"))
                  (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/WRITE
                                                        java.nio.file.StandardOpenOption/CREATE])))
               (catch Exception _ nil))]
      (if-not ch
        (f)
        (with-open [^java.nio.channels.FileChannel ch ch]
          (let [deadline (+ (System/currentTimeMillis) lock-wait-ms)]
            (loop []
              (let [lock (try (.tryLock ch) (catch Exception _ nil))]
                (cond
                  lock (binding [*held* (conj *held* project-root)] (f))
                  (> (System/currentTimeMillis) deadline) (f)
                  :else (do (Thread/sleep 25) (recur)))))))))))

(defmacro with-lock [project-root & body]
  `(call-with-lock ~project-root (fn [] ~@body)))

;; ------------------------------------------------------------------ texts by content

(defn- blob-file [project-root sha] (file project-root (str "blobs/" sha)))

(defn put-blob!
  "Keeps `text` (once per content) and returns its SHA-1, which `blob` takes."
  [project-root text]
  (let [sha (files/sha1 text)
        f (blob-file project-root sha)]
    (when-not (fs/exists? f) (write! f text))
    sha))

(defn blob
  "The text kept under `sha`, or nil."
  [project-root sha]
  (when sha
    (let [f (blob-file project-root sha)]
      (try (when (fs/regular-file? f) (slurp f)) (catch Exception _ nil)))))

(defn gc-blobs!
  "Deletes the kept texts whose SHA-1 is not in `keep`."
  [project-root keep]
  (let [dir (fs/path (project-dir project-root) "blobs")]
    (when (fs/directory? dir)
      (doseq [f (fs/list-dir dir)
              :when (not (contains? keep (str (fs/file-name f))))]
        (try (fs/delete f) (catch Exception _ nil))))))
