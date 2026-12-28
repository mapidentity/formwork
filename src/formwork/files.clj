(ns formwork.files
  "The project's Clojure files on disk: finding them, telling whether they changed, and
   rewriting one safely.

   The walk stays inside the project: it does not follow symbolic links, does not descend
   into build output, dependency trees or version-control directories, and treats a nested
   git repository or worktree as another project. Rewrites go to the file a symbolic link
   points to (the link stays), replace the file atomically where that keeps its identity
   (one link, owned by this user), and happen only when the file still holds the text formwork
   checked."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def clojure-extensions #{"clj" "cljs" "cljc" "cljd" "bb" "edn"})

(defn clojure-file? [path]
  (contains? clojure-extensions (some-> (fs/extension (str path)) str/lower-case)))

(def skip-dirs
  "Directories that hold no source of the project's own."
  #{".git" ".hg" ".svn" ".cpcache" ".clj-kondo" ".lsp" ".shadow-cljs" ".formwork" ".calva"
    "target" "node_modules"})

(def max-size
  "Files of this size (bytes) or larger are not followed: generated code and data dumps. An edit
   tool's change to one is still checked; a shell command's change to one is not noticed, and
   formatting at the end of a turn, automatic verification and the analysis of other files'
   calls into it leave it out (`oversized` names them for doctor and the session's start).
   Checking a change of a large file costs up to about 8 s per MB (both texts linted, the
   nesting rule over the whole file): a shell command's change to a file just under this size,
   with a repair, took 34 s on a development machine, within a hook's 60 s."
  4000000)

(defn- walk
  "Calls (visit relative-path size modified-millis) for each Clojure file under `root` the walk
   reaches."
  [root visit]
  (let [root-path (fs/path root)]
    (when (fs/directory? root-path)
      (fs/walk-file-tree
       root-path
       {:follow-links false
        :pre-visit-dir (fn [dir _]
                         (if (and (not= dir root-path)
                                  (or (contains? skip-dirs (str (fs/file-name dir)))
                                      (fs/exists? (fs/path dir ".git"))))
                           :skip-subtree
                           :continue))
        :visit-file (fn [f ^java.nio.file.attribute.BasicFileAttributes attrs]
                      (when (and (.isRegularFile attrs) (clojure-file? f))
                        (visit (str/join "/" (map str (fs/relativize root-path f)))
                               (.size attrs)
                               (.toMillis (.lastModifiedTime attrs))))
                      :continue)
        :visit-file-failed (fn [_ _] :continue)}))))

(defn scan
  "{relative-path [modified-millis size]} of the Clojure files under `root` (smaller than
   `max-size`)."
  [root]
  (let [acc (volatile! (transient {}))]
    (walk root (fn [rel size modified]
                 (when (< size max-size)
                   (vswap! acc assoc! rel [modified size]))))
    (persistent! @acc)))

(defn oversized
  "[[relative-path size] ...] of the Clojure files under `root` that `scan` leaves out for their
   size, largest first."
  [root]
  (let [acc (volatile! [])]
    (walk root (fn [rel size _]
                 (when (>= size max-size)
                   (vswap! acc conj [rel size]))))
    (vec (sort-by (fn [[rel size]] [(- size) rel]) @acc))))

(defn describe-size
  "A file size for people: 5.2 MB, 640 KB."
  [bytes]
  (if (>= bytes 1000000)
    (str (str/replace (format "%.1f" (/ bytes 1e6)) #"\.0$" "") " MB")
    (str (max 1 (Math/round (/ bytes 1e3))) " KB")))

(defn stamp
  "[modified-millis size] of a file, or nil when it does not exist."
  [f]
  (when (fs/regular-file? f)
    [(fs/file-time->millis (fs/last-modified-time f)) (fs/size f)]))

(defn sha1 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-1") (.getBytes s "UTF-8"))]
    (str/join (map #(format "%02x" %) d))))

(defn inside?
  "Is `path` (after following links) inside directory `dir`?"
  [dir path]
  (try (fs/starts-with? (fs/canonicalize path) (fs/canonicalize dir))
       (catch Exception _ false)))

;; ------------------------------------------------------------------ rewriting a source file

(def posix?
  "Does the file system keep POSIX permissions (not on Windows)?"
  (contains? (set (.supportedFileAttributeViews (java.nio.file.FileSystems/getDefault))) "posix"))

(defn- by-rename?
  "Can the file be replaced by renaming a new file over it without changing what it is: one
   link, owned by this user, on a file system with POSIX attributes?"
  [real]
  (try (and posix?
            (= 1 (java.nio.file.Files/getAttribute real "unix:nlink" (into-array java.nio.file.LinkOption [])))
            (= (str (fs/owner real)) (System/getProperty "user.name")))
       (catch Exception _ false)))

(defn- replace-by-rename! [real text]
  (let [tmp (fs/create-temp-file {:dir (fs/parent real) :prefix (str "." (fs/file-name real) ".") :suffix ".formwork"})]
    (try
      (spit (str tmp) text)
      (fs/set-posix-file-permissions tmp (fs/posix-file-permissions real))
      (fs/move tmp real {:replace-existing true :atomic-move true})
      (catch Exception e
        (fs/delete-if-exists tmp)
        (throw e)))))

(defn write-source!
  "Replaces the text of the source file `path` with `new-text` — only when it still holds
   `expected`, the text formwork checked; a file changed in the meantime (by the agent, an
   editor, another session) is left alone. Returns :written, :changed (left alone) or
   {:error message}."
  [path expected new-text]
  (try
    (let [real (fs/real-path path)]
      (if (not= expected (slurp (str real)))
        :changed
        (do (if (by-rename? real)
              (try (replace-by-rename! real new-text)
                   (catch Exception _ (spit (str real) new-text)))
              (spit (str real) new-text))
            :written)))
    (catch Exception e
      {:error (or (ex-message e) (str (class e)))})))
