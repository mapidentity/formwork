(ns formwork.format
  "Formatting with the project's formatter, conservatively.

   Which formatter: the :format/formatter setting (formwork.config) — explicit configuration,
   else what the project's tooling shows (its formatting command, then its formatter files),
   else cljfmt with its standard defaults. Its rules come from the project's own file
   (.cljfmt.edn and the other names cljfmt reads, project.clj :cljfmt, .zprintrc,
   .zprint.edn); formwork adds none.

   Which installation of it (`installation`), so that a form comes out as the project's own
   formatting would leave it:
     1. a program configured with :format {:executable [...]} (the formatter's own program);
     2. a version of the formatter's library the project declares (deps.edn, bb.edn,
        project.clj), loaded into formwork's Babashka process once `formwork setup` has fetched
        or found it and recorded its jar: the project chose that version, and the project's
        own dependency resolution can put any jar under it in ~/.m2, so you consent;
     3. the formatter's program on the PATH (`zprint`, `cljfmt`);
     4. formwork's own library, at the version formwork pins (`libraries`).
   A program reads a form on stdin and writes it formatted on stdout, in a private directory
   of formwork's, so that it finds no project file by itself. It gets the project's settings
   only as data formwork read: zprint an options map on its command line (refused when it
   holds a list or a symbol, which zprint's command line evaluates); cljfmt a --config file
   (an .edn file as it is; of a .clj file, which cljfmt reads with `#=` evaluation on, only
   formwork's copy of the data, read with it off).

   How: only top-level forms that changed
   are formatted — forms whose text does not occur in the baseline (the file as it was before
   the agent's changes); everything else keeps its bytes. A formatted form is kept only when
   it differs from the original in layout alone (same tokens and comments in the same order);
   otherwise it is left as it was and reported. Delimiter repair is separate and runs first: a file that does not read
   is never formatted.

   When: on request (`formwork format`). Automatic formatting (:format/auto) is off by
   default: whether it helps an agent has not been measured, and text that changes under
   the agent makes its next exact-text edit fail (docs/DESIGN.md)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [formwork.files :as files]
            [formwork.runtime :as runtime]
            [formwork.state :as state]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as parser]))

(def libraries
  "formwork's own versions of the formatter libraries (installation 4)."
  {:cljfmt '{dev.weavejester/cljfmt {:mvn/version "0.13.1"}}
   :zprint '{zprint/zprint {:mvn/version "1.3.0"}}})

(def programs
  "The formatters' programs, looked for on the PATH (installation 3)."
  {:cljfmt "cljfmt" :zprint "zprint"})

(def program-timeout-ms
  "How long a formatter program may take for one form. The native programs answer in tens of
   milliseconds; a JVM one (zprint's uberjar) in seconds."
  10000)

;; ------------------------------------------------------------------ installations

(defn default-installation [formatter]
  {:formatter formatter :kind :library :deps (get libraries formatter) :origin :default})

(defn- as-installation
  "An installation map; a formatter keyword stands for formwork's own library."
  [x]
  (cond (map? x) x
        (#{:cljfmt :zprint} x) (default-installation x)
        :else {:formatter x :kind :none}))

(defn- program
  "An installation that runs `command` (a vector). A first word with a slash is a path,
   relative to `root`; one without is looked for on the PATH."
  [formatter command origin source {:keys [root which] :or {which fs/which}}]
  (let [exe (first command)
        path (if (str/includes? exe "/")
               (let [f (fs/path (or root ".") exe)]
                 (when (and (fs/regular-file? f) (fs/executable? f)) (str (fs/absolutize f))))
               (some-> (which exe) str))]
    (cond-> {:formatter formatter :kind :executable :command (vec command) :origin origin :source source}
      path (assoc :path path)
      (not path) (assoc :missing (str "`" exe "` (" source ") was not found.")))))

(defn installation
  "Which installation of `formatter` formats the project's code, the first that applies:
     1. `configured` {:command [...] :source text}: a program the user, or a .formwork.edn they
        trust, named;
     2. `declared` [{:deps {lib {:mvn/version v}} :source text} ...] (formwork.discovery): a
        version of the formatter's library the project declares; the first is used;
     3. the formatter's program on the PATH, unless `programs?` is false;
     4. formwork's own library.
   Returns {:formatter :kind (:executable | :library | :none) :origin (:configured | :declared
   | :path | :default) :source ...} with :command and :path (or :missing) for a program, :deps
   for a library."
  [formatter {:keys [configured declared programs? which root] :or {programs? true which fs/which}}]
  (cond
    (not (#{:cljfmt :zprint} formatter)) {:formatter formatter :kind :none}
    (seq (:command configured)) (program formatter (:command configured) :configured (:source configured)
                                         {:root root :which which})
    (seq declared) (let [[d & more] declared]
                     (cond-> {:formatter formatter :kind :library :deps (:deps d) :origin :declared :source (:source d)}
                       more (assoc :also (vec more))))
    (and programs? (which (get programs formatter))) (program formatter [(get programs formatter)] :path "the PATH"
                                                              {:which which})
    :else (default-installation formatter)))

(defn- coordinates [deps]
  (str/join " " (map (fn [[l {v :mvn/version}]] (str l " " v)) deps)))

(defn describe-installation
  "The installation in a few words, for doctor and setup."
  [inst]
  (let [{:keys [formatter kind origin source command path deps]} (as-installation inst)]
    (case kind
      :executable (str (if (= :path origin)
                         (str "the " (first command) " on the PATH")
                         (str "`" (str/join " " command) "` (" source ")"))
                       (when path (str ": " path)))
      :library (str (coordinates deps)
                    (if (= :declared origin)
                      (str ", declared in " source ", as a library in formwork")
                      (str ", formwork's own, as a library (the project declares no version and no "
                           (get programs formatter) " is on the PATH)")))
      "none")))

(def ^:private loaded
  "formatter -> {:deps the library loaded (or tried) in this process, :result :ok | message}."
  (atom {}))

(defn- jar-file
  "Where the library's jar is in the local Maven repository."
  [deps]
  (let [[lib {v :mvn/version}] (first deps)
        group (str/replace (or (namespace lib) (name lib)) "." "/")]
    (fs/path (System/getProperty "user.home") ".m2" "repository" group (name lib) v (str (name lib) "-" v ".jar"))))

(defn- sha-256 [f]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (fs/read-all-bytes f))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- set-up-file
  "formwork setup's record of the declared versions you let it load: {[lib version] sha-256}."
  []
  (some-> (state/private-dir! "formatter") (fs/path "set-up.edn") str))

(defn- set-up?
  "Did `formwork setup` record this declared library, with the jar that is there now?"
  [deps]
  (let [[lib {v :mvn/version}] (first deps)
        jar (jar-file deps)
        recorded (some-> (set-up-file) state/read-edn (get [lib v]))]
    (boolean (and recorded (fs/regular-file? jar) (= recorded (sha-256 jar))))))

(defn- record-set-up! [deps]
  (when-let [f (set-up-file)]
    (let [[lib {v :mvn/version}] (first deps)]
      (state/write-edn! f (assoc (or (state/read-edn f) {}) [lib v] (sha-256 (jar-file deps)))))))

(defn in-local-repository?
  "Is a library installation's jar in the local Maven repository?"
  [inst]
  (let [{:keys [kind deps]} (as-installation inst)]
    (and (= :library kind) (fs/exists? (jar-file deps)))))

(defn installed?
  "Is the installation there to use? A library: in the local Maven repository (formwork
   downloads it only in `formwork setup`; everything else uses what is there), and for one the
   project declares, recorded by `formwork setup` with that jar. A program: found. A formatter
   keyword stands for formwork's own library."
  [inst]
  (let [{:keys [kind deps path origin]} (as-installation inst)]
    (case kind
      :library (and (fs/exists? (jar-file deps))
                    (or (not= :declared origin) (set-up? deps)))
      :executable (some? path)
      false)))

(defn- load-engine!
  "Loads a library installation into this process. Returns :ok or an error message. Fetches it
   from Clojars only when `fetch?` (formwork setup). One version of a library per process."
  [inst & [fetch?]]
  (let [{:keys [formatter deps origin source] :as inst} (as-installation inst)
        prev (get @loaded formatter)]
    (cond
      (and prev (= deps (:deps prev))) (:result prev)
      (and prev (= :ok (:result prev)))
      (str (coordinates (:deps prev)) " is already loaded in this process, so " (coordinates deps)
           " cannot be loaded beside it.")
      :else
      (let [r (try
                (when-not (or fetch? (installed? inst))
                  (throw (ex-info (if (and (= :declared origin) (fs/exists? (jar-file deps)))
                                    (str "The " (name formatter) " library the project declares (" source ", "
                                         (coordinates deps) ") is not set up: `formwork setup` lets formwork "
                                         "load it (the copy in your local Maven repository)")
                                    (str "The " (name formatter) " library"
                                         (when (= :declared origin) (str " the project declares (" source ")"))
                                         " is not installed: run `formwork setup` to fetch it ("
                                         (coordinates deps) ", from Clojars)"))
                                  {::missing true})))
                (case (runtime/runtime-name)
                  :bb ((requiring-resolve 'babashka.deps/add-deps) {:deps deps})
                  :jolt ((requiring-resolve 'jolt.deps/add-deps) {:deps deps})
                  (throw (ex-info (str "Loading a formatter library is not supported on "
                                       (name (runtime/runtime-name)) ".")
                                  {})))
                (case formatter
                  :cljfmt (require 'cljfmt.core 'cljfmt.config)
                  :zprint (require 'zprint.core))
                :ok
                (catch Throwable t
                  (if (::missing (ex-data t))
                    (str (ex-message t) ".")
                    (str "The " (name formatter) " library (" (coordinates deps) ") could not be loaded ("
                         (ex-message t) ")."))))]
        (swap! loaded assoc formatter {:deps deps :result r})
        r))))

(defn install!
  "Fetches a library installation (formwork setup). Returns :ok or an error message. A program
   needs nothing fetched."
  [inst]
  (let [{:keys [formatter kind] :as inst} (as-installation inst)]
    (case kind
      :library (do (swap! loaded dissoc formatter)
                   (let [r (load-engine! inst true)]
                     (when (and (= :ok r) (= :declared (:origin inst))) (record-set-up! (:deps inst)))
                     r))
      :executable (if (:path inst) :ok (:missing inst))
      (str "Unknown formatter " formatter "."))))

(defn available?
  "Can the installation (or a formatter keyword: formwork's own library) be used here?
   {:ok true} or {:error message}. A library is loaded; a program is only looked for."
  [inst]
  (let [{:keys [formatter kind] :as inst} (as-installation inst)]
    (case kind
      :library (let [r (load-engine! inst)] (if (= :ok r) {:ok true} {:error r}))
      :executable (if (:path inst) {:ok true} {:error (:missing inst)})
      {:error (if (= :none formatter)
                "Formatting is switched off (:format/formatter :none)."
                (str "Unknown formatter " formatter "."))})))

;; ------------------------------------------------------------------ programs

(def ^:private work-dir
  (delay (or (state/private-dir! "formatter")
             (str (fs/create-temp-dir {:prefix "formwork-formatter-"})))))

(defn- first-line [s]
  (some-> s str/trim not-empty str/split-lines first))

(defn- run-program
  "Runs `command` with `text` on stdin in formwork's private directory. Returns {:out :err};
   throws with the program's message when it fails, or after `program-timeout-ms`."
  [command text]
  (let [proc (apply p/process {:dir (str @work-dir) :in text :out :string :err :string} command)
        r (deref proc program-timeout-ms ::timeout)]
    (cond
      (= ::timeout r) (do (p/destroy-tree proc)
                          (throw (ex-info (str "`" (first command) "` did not answer within "
                                               (quot program-timeout-ms 1000) " s") {})))
      (zero? (:exit r)) (select-keys r [:out :err])
      :else (throw (ex-info (str "`" (first command) "` exited with " (:exit r)
                                 (when-let [m (or (first-line (:err r)) (first-line (:out r)))] (str ": " m)))
                            {})))))

(defn- base-command
  "A program installation's command, its first word resolved to the path found."
  [{:keys [path command]}]
  (into [path] (rest command)))

(defn program-version
  "The version a formatter program reports (`zprint -v`, on stderr; `cljfmt --version`), or
   nil."
  [inst]
  (let [{:keys [formatter path] :as inst} (as-installation inst)]
    (when path
      (try (let [{:keys [out err]} (run-program (conj (base-command inst) (if (= :zprint formatter) "-v" "--version")) "")]
             (re-find #"\d+(?:\.\d+)+[\w.-]*" (str out "\n" err)))
           (catch Throwable _ nil)))))

;; ------------------------------------------------------------------ the formatters

(defn- cljfmt-options
  "The project's cljfmt configuration as cljfmt itself reads it (from the module root up).
   cljfmt reads a .cljfmt.clj with the Clojure reader; with *read-eval* off, `#=(…)` in such a
   file is refused instead of run inside formwork."
  [root]
  (binding [*read-eval* false]
    ((resolve 'cljfmt.config/load-config) (str root))))

(defn- zprint-options
  "The project's zprint options: the file found by discovery, read as data."
  [config-file]
  (if (and config-file (fs/regular-file? config-file))
    (edn/read-string (slurp (str config-file)))
    {}))

(defn- code-in
  "The first list or symbol in data, or nil: what zprint's command line would evaluate."
  [x]
  (cond (or (seq? x) (symbol? x)) x
        (map? x) (some code-in (concat (keys x) (vals x)))
        (coll? x) (some code-in x)))

(defn- zprint-program-args
  "The zprint program's command line: the command and the project's options as a map."
  [command config-file]
  (let [opts (zprint-options config-file)]
    (when-let [c (code-in opts)]
      (throw (ex-info (str "the project's zprint options hold code (" (pr-str c) "), which zprint's command line "
                           "would evaluate; formwork passes it only data") {})))
    (cond-> (vec command) (seq opts) (conj (pr-str opts)))))

(defn- cljfmt-program-args
  "The cljfmt program's command line: `fix`, the project's configuration file, stdin. An .edn
   file is passed as it is (cljfmt reads it as EDN). A .clj file never is: cljfmt reads a .clj
   --config with `#=` evaluation on. Its data, read with evaluation off, is written to a file
   of formwork's, which must read back without evaluation."
  [command config-file]
  (let [config (cond
                 (nil? config-file) nil
                 (= "edn" (fs/extension config-file)) (str config-file)
                 :else (let [data (binding [*read-eval* false] (read-string (slurp (str config-file))))
                             text (binding [*print-dup* false *print-meta* false] (pr-str data))
                             _ (binding [*read-eval* false] (read-string text))
                             f (fs/path @work-dir (str "cljfmt-" (subs (files/sha1 text) 0 12) ".clj"))]
                         (when-not (fs/exists? f) (spit (str f) text))
                         (str f)))]
    (-> (vec command) (conj "fix") (into (when config ["--config" config])) (conj "-"))))

(defn- formatter-fn
  "A function from form text to formatted form text for the project. `inst` is an installation
   (or a formatter keyword: formwork's own library)."
  [inst {:keys [root formatter-config]}]
  (let [{:keys [formatter kind] :as inst} (as-installation inst)]
    (if (= :executable kind)
      (let [args (delay (case formatter
                          :zprint (zprint-program-args (base-command inst) formatter-config)
                          :cljfmt (cljfmt-program-args (base-command inst) formatter-config)))]
        (fn [text] (str/trimr (:out (run-program @args text)))))
      (case formatter
        :cljfmt (let [opts (cljfmt-options root)
                      reformat (resolve 'cljfmt.core/reformat-string)]
                  (fn [text] (reformat text opts)))
        :zprint (let [opts (zprint-options formatter-config)
                      zprint-file-str (resolve 'zprint.core/zprint-file-str)]
                  (fn [text] (str/trimr (zprint-file-str text "formwork" opts))))))))

;; ------------------------------------------------------------------ safety

(defn- tokens
  "The form as structure and atoms in order — node kinds, every token, every comment —
   without whitespace, newlines and commas. Two texts with the same tokens differ only in
   layout, so they mean the same, evaluate in the same order and keep the same comments.
   (Stricter than comparing the data read: it also refuses reordered map keys.)"
  [text]
  (try
    (->> (tree-seq n/inner? n/children (parser/parse-string-all text))
         (remove #(#{:whitespace :newline :comma} (n/tag %)))
         (mapv #(if (n/inner? %) (n/tag %) [(n/tag %) (str/trim (n/string %))])))
    (catch Exception _ ::unreadable)))

(defn- layout-only? [a b]
  (let [ta (tokens a)]
    (and (not= ::unreadable ta) (= ta (tokens b)))))

;; ------------------------------------------------------------------ forms

(defn- top-level
  "The file as a vector of [kind text line column] pieces, kind :form for top-level forms."
  [text]
  (let [root (parser/parse-string-all text)]
    (loop [nodes (n/children root) line 1 col 1 acc []]
      (if-let [node (first nodes)]
        (let [s (n/string node)
              lines (str/split s #"\n" -1)
              next-line (+ line (dec (count lines)))
              next-col (if (> (count lines) 1) (inc (count (peek lines))) (+ col (count s)))
              kind (if (#{:whitespace :newline :comma :comment} (n/tag node)) :space :form)]
          (recur (rest nodes) next-line next-col (conj acc [kind s line col])))
        acc))))

(defn- unchanged-test
  "A test for 'this top-level form was there before': its text is one of the baseline's
   top-level forms; for a baseline that does not read (the session started while the file was
   broken), its text occurs in the baseline. nil without a baseline: every form is changed."
  [baseline]
  (when (string? baseline)
    (if-let [old (try (frequencies (keep (fn [[kind s]] (when (= :form kind) s)) (top-level baseline)))
                      (catch Exception _ nil))]
      #(pos? (get old % 0))
      #(str/includes? baseline %))))

(defn format-text
  "Formats the changed top-level forms of `text`. `baseline` is the text before the agent's
   changes (nil: every form counts as changed; :all as well). Returns
   {:text new-text :formatted [{:line l :end-line l2}] :skipped [{:line l :why w}]}.
   `:installation` (formwork.format/installation) says which installation formats; without
   it, formwork's own library of `:formatter`."
  [text {:keys [formatter installation baseline] :as opts}]
  (let [fmt (formatter-fn (or installation formatter) opts)
        unchanged? (unchanged-test baseline)
        pieces (top-level text)
        results (for [[kind s line col] pieces]
                  (cond
                    (not= :form kind) {:text s}
                    (and unchanged? (unchanged? s)) {:text s}   ; unchanged form
                    (not= 1 col) {:text s :skipped {:line line :why "does not start at the beginning of a line"}}
                    :else
                    (let [out (try (fmt s) (catch Throwable t (ex-info (ex-message t) {})))]
                      (cond
                        (instance? Throwable out) {:text s :skipped {:line line :why (str "formatter error: " (ex-message out))}}
                        (= out s) {:text s}
                        (not (layout-only? s out))
                        {:text s :skipped {:line line :why "the formatter would change more than layout"}}
                        :else {:text out :formatted {:line line :end-line (+ line (count (re-seq #"\n" s)))}}))))]
    {:text (apply str (map :text results))
     :formatted (vec (keep :formatted results))
     :skipped (vec (keep :skipped results))}))

(defn layout-fn
  "A function from Clojure text to the installation's layout of it (nil when the formatter
   fails on that text), or nil when the installation cannot be used here. It never downloads: a
   library that is not installed means nil. Used to tell a layout the project's formatter makes
   from a nesting mistake (formwork.check). `inst` an installation, or a formatter keyword
   (formwork's own library); `opts` as for `format-text`: :root, :formatter-config."
  [inst opts]
  (when (:ok (available? inst))
    (let [f (formatter-fn inst opts)]
      (fn [text] (try (f text) (catch Throwable _ nil))))))

(defn describe-formatter
  "A short name of the formatter and its configuration source for notes."
  [formatter {:keys [formatter-config]}]
  (str (name formatter)
       (if formatter-config
         (str " (" (fs/file-name formatter-config) ")")
         " (standard settings)")))
