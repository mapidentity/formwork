(ns formwork.config
  "The effective configuration of formwork for one project, and where each value came from.

   Precedence, highest first:
     1. invocation   command-line options and FORMWORK_* environment variables
     2. formwork     .formwork.edn in the module root or above it, up to the repository root
     3. project      the project's own tooling (formatter files, tasks, aliases, project files)
     4. user         $XDG_CONFIG_HOME/formwork/config.edn (default ~/.config/formwork/config.edn)
     5. default      built in; the research-backed minimal configuration

   formwork configuration controls integration only — what runs automatically, which command
   or formatter to use.

   Trust: a setting that makes formwork run the project's own code without anyone asking for
   it (`needs-trust`: automatic verification, a formatter program) takes effect from
   .formwork.edn only when the
   user trusts that file (`formwork trust`, recorded with the file's content in
   $XDG_CONFIG_HOME/formwork/trusted.edn: a changed file needs trusting again), or when the
   file lies in a folder the user trusts at any content: `:trust {:projects [\"/workspace\"]}`
   (or `:all`) in the user configuration, or FORMWORK_TRUST (folders separated by `:`, `all`
   or `none`), which replaces it. Neither depends on the file's path or content as trusted.edn
   does, so it survives a rebuilt container and covers new worktrees. A cloned repository
   cannot switch on automatic execution of its own commands, and cannot trust itself (`:trust`
   is read only from the user's own configuration); the user can, with an option, an
   environment variable or the user configuration. Lint rules stay in .clj-kondo/, formatting
   rules in the formatter's own file; formwork never duplicates or overrides them.

   .formwork.edn (all keys optional):
     {:runtime :bb                          ; jvm | bb | lein | none | auto
      :test    {:command [\"bb\" \"test\"]}       ; the whole suite; a vector, run without a shell
      :format  {:formatter :zprint          ; cljfmt | zprint | none
                :executable [\"zprint\"]       ; the formatter's own program (false: none, use a library)
                :command [\"bb\" \"fmt\"]          ; whole-project formatting, on request only
                :auto :off}                  ; off | edit | batch | finish
      :verify  {:auto :off}                 ; off | batch | each
      :lint    {:enabled true :report #{:broken :suspicious}}  ; or by level: #{:error :warning}
      :tools   []                           ; extra agent tools: eval test outline replace-form insert-form
                                            ; (attached-eval: only from the user's config, FORMWORK_TOOLS or --tools)
      :loop    {:enabled true               ; read what the project's own tools report (formwork-report)
                :wait-ms 2000               ; after an edit: wait this long for the project's load report
                :stop :block}               ; block | report | off: a failed load of the agent's text at Stop
      :files   {:max-mb 4}}                 ; Clojure files this large or larger (MB) are not followed"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [formwork.files :as files]))

(def defaults
  {:runtime :auto
   :format/formatter :cljfmt
   :format/auto :off
   :verify/auto :off
   :lint/enabled true
   :lint/report #{:broken :suspicious}
   :tools #{}
   :loop/enabled true
   :loop/wait-ms 2000
   :loop/stop :block
   :files/max-mb 4})

(def needs-trust
  "Settings that make formwork run project code automatically (see the namespace doc)."
  #{:verify/auto :format/executable})

(defn- runs-code?
  "Does this value of a `needs-trust` setting run anything? (:verify/auto :off and
   :format/executable false do not.)"
  [k v]
  (case k
    :verify/auto (not= :off v)
    :format/executable (sequential? v)
    false))

(defn attach-dir
  "Where `formwork attach` keeps its grants: $XDG_CONFIG_HOME/formwork (empty: ~/.config/formwork)."
  []
  (str (fs/path (or (some-> (System/getenv "XDG_CONFIG_HOME") not-empty)
                    (str (fs/path (System/getProperty "user.home") ".config")))
                "formwork")))

(defn user-config-file []
  (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (str (fs/path (System/getProperty "user.home") ".config")))
                "formwork" "config.edn")))

(defn- read-user-config []
  (let [f (user-config-file)]
    (when (fs/regular-file? f)
      (try (edn/read-string (slurp f)) (catch Exception _ nil)))))

(defn trust-file []
  (str (fs/path (fs/parent (user-config-file)) "trusted.edn")))

(defn- read-trust []
  (let [f (trust-file)]
    (or (when (fs/regular-file? f) (try (edn/read-string (slurp f)) (catch Exception _ nil))) {})))

(defn- trusted-folder
  "A trusted folder as the user wrote it, as an absolute path: `~` is the home directory. nil for
   anything else (a relative path would depend on where formwork runs)."
  [x]
  (when-let [s (some-> x str str/trim not-empty)]
    (let [home (System/getProperty "user.home")
          s (cond (= "~" s) home
                  (str/starts-with? s "~/") (str (fs/path home (subs s 2)))
                  :else s)]
      (when (fs/absolute? s) s))))

(defn trust-setting
  "The folders in which the user trusts every .formwork.edn, at any content, or nil:
   {:folders :all|[absolute path …] :ignored [entries that are not absolute paths] :source
   :invocation|:user, :variable or :file}. FORMWORK_TRUST (`all`, `none`, or folders separated
   by `:`) replaces `:trust {:projects …}` in the user configuration. Never read from a
   project's .formwork.edn: a repository cannot trust itself."
  []
  (let [folders (fn [entries]
                  (let [entries (vec (remove #(str/blank? (str %)) entries))]
                    {:folders (vec (keep trusted-folder entries))
                     :ignored (vec (remove trusted-folder entries))}))]
    (if-let [env (some-> (System/getenv "FORMWORK_TRUST") str/trim not-empty)]
      (merge {:source :invocation :variable "FORMWORK_TRUST"}
             (case (str/lower-case env)
               "all" {:folders :all :ignored []}
               ("none" "off") {:folders [] :ignored []}
               (folders (str/split env (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator))))))
      (let [p (get-in (read-user-config) [:trust :projects])]
        (when (some? p)
          (merge {:source :user :file (user-config-file)}
                 (cond (#{:all "all"} p) {:folders :all :ignored []}
                       (coll? p) (folders p)
                       :else (folders [p]))))))))

(defn trust-of
  "Why the user trusts this .formwork.edn as it is now, or nil:
   {:by :folder :folder f-or-:all :source … :variable|:file …} (`trust-setting`), or
   {:by :command} (`formwork trust`, for this content at this path)."
  [file]
  (when (and file (fs/regular-file? file))
    (let [canon (fs/canonicalize file)]
      (or (when-let [{:keys [folders] :as t} (trust-setting)]
            (when-let [f (if (= :all folders)
                           :all
                           (first (filter #(fs/starts-with? canon (fs/canonicalize %)) folders)))]
              (-> t (dissoc :folders :ignored) (assoc :by :folder :folder f))))
          (when (= (get (read-trust) (str canon)) (files/sha1 (slurp (str file))))
            {:by :command})))))

(defn trusted?
  "Does the user trust this .formwork.edn, as it is now?"
  [file]
  (boolean (trust-of file)))

(defn describe-trust
  "A `trust-of` result in words, for doctor, config and trust."
  [{:keys [by folder source variable file]}]
  (if (= :command by)
    "`formwork trust`"
    (str (if (= :invocation source) variable (str ":trust in " file))
         ", " (if (= :all folder) "all projects" (str "folder " folder)))))

(defn trust!
  "Records (or with `remove?` forgets) the user's trust in `file` as it is now."
  [file & [remove?]]
  (let [f (trust-file)
        k (str (fs/canonicalize file))
        m (cond-> (dissoc (read-trust) k) (not remove?) (assoc k (files/sha1 (slurp (str file)))))]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str m))
    m))

(defn- kw [x] (when (some? x) (keyword (str/lower-case (name x)))))

(defn- words [s]
  (when (some? s)
    (if (coll? s) (vec s) (vec (remove str/blank? (str/split (str s) #"[,\s]+"))))))

(defn- command
  "A command as a vector of strings. A string is split on whitespace (no shell is involved, so
   quoting and expansion do not apply: use a vector for anything else)."
  [x]
  (cond (and (sequential? x) (seq x) (every? string? x)) (vec x)
        (and (string? x) (not (str/blank? x))) (vec (str/split (str/trim x) #"\s+"))))

(defn- executable
  "A formatter program setting: false (none: a library formats) or a command vector."
  [x]
  (if (or (false? x) (#{"none" "false"} (some-> x str str/trim str/lower-case)))
    false
    (command x)))

(defn- size-mb
  "A file-size limit in MB (decimal): a positive number, or nil."
  [x]
  (let [v (cond (number? x) x
                (string? x) (parse-double (str/trim x)))]
    (when (and v (pos? v) (Double/isFinite (double v))) v)))

(defn- from-file
  "The keys formwork knows, from a .formwork.edn or user config map."
  [m]
  (when (map? m)
    (cond-> {}
      (contains? m :runtime) (assoc :runtime (kw (:runtime m)))
      (get-in m [:test :command]) (assoc :test/command (command (get-in m [:test :command])))
      (contains? (:format m) :formatter) (assoc :format/formatter (kw (get-in m [:format :formatter])))
      (get-in m [:format :command]) (assoc :format/command (command (get-in m [:format :command])))
      (some? (executable (get-in m [:format :executable]))) (assoc :format/executable (executable (get-in m [:format :executable])))
      (contains? (:format m) :auto) (assoc :format/auto (kw (get-in m [:format :auto])))
      (contains? (:verify m) :auto) (assoc :verify/auto (let [v (get-in m [:verify :auto])]
                                                          (cond (true? v) :batch (false? v) :off :else (kw v))))
      (contains? (:lint m) :enabled) (assoc :lint/enabled (boolean (get-in m [:lint :enabled])))
      (contains? (:lint m) :report) (assoc :lint/report (set (map kw (get-in m [:lint :report]))))
      (contains? m :tools) (assoc :tools (set (map kw (words (:tools m)))))
      (contains? (:loop m) :enabled) (assoc :loop/enabled (boolean (get-in m [:loop :enabled])))
      (integer? (get-in m [:loop :wait-ms])) (assoc :loop/wait-ms (max 0 (min 10000 (get-in m [:loop :wait-ms]))))
      (#{:block :report :off} (kw (get-in m [:loop :stop]))) (assoc :loop/stop (kw (get-in m [:loop :stop])))
      (size-mb (get-in m [:files :max-mb])) (assoc :files/max-mb (size-mb (get-in m [:files :max-mb]))))))

(defn- from-invocation
  "Command-line options (parsed, keyword keys) and FORMWORK_* environment variables; options win."
  [opts]
  (let [env #(some-> (System/getenv %) str/trim not-empty)
        pick (fn [opt var] (or (get opts opt) (env var)))]
    (cond-> {}
      (pick :runtime "FORMWORK_RUNTIME") (assoc :runtime (kw (pick :runtime "FORMWORK_RUNTIME")))
      (pick :verify "FORMWORK_VERIFY") (assoc :verify/auto (let [v (kw (pick :verify "FORMWORK_VERIFY"))]
                                                            (case v :on :batch :true :batch :false :off v)))
      (pick :formatter "FORMWORK_FORMATTER") (assoc :format/formatter (kw (pick :formatter "FORMWORK_FORMATTER")))
      (pick :format-auto "FORMWORK_FORMAT_AUTO") (assoc :format/auto (kw (pick :format-auto "FORMWORK_FORMAT_AUTO")))
      (some? (executable (env "FORMWORK_FORMAT_EXECUTABLE"))) (assoc :format/executable (executable (env "FORMWORK_FORMAT_EXECUTABLE")))
      (pick :tools "FORMWORK_TOOLS") (assoc :tools (set (keep #(when-not (= "none" %) (kw %))
                                                             (words (pick :tools "FORMWORK_TOOLS")))))
      (= "none" (env "FORMWORK_CLJ_KONDO")) (assoc :lint/enabled false)
      (env "FORMWORK_LOOP") (assoc :loop/enabled (not (#{"off" "false" "0" "no"} (str/lower-case (env "FORMWORK_LOOP")))))
      (some-> (env "FORMWORK_LOOP_WAIT_MS") parse-long) (assoc :loop/wait-ms (max 0 (min 10000 (parse-long (env "FORMWORK_LOOP_WAIT_MS")))))
      (#{:block :report :off} (kw (env "FORMWORK_LOOP_STOP"))) (assoc :loop/stop (kw (env "FORMWORK_LOOP_STOP")))
      (size-mb (env "FORMWORK_FILES_MAX_MB")) (assoc :files/max-mb (size-mb (env "FORMWORK_FILES_MAX_MB"))))))

(defn- from-project
  "What the project's own tooling says, as far as it concerns formwork's settings."
  [{:keys [formatters tasks]}]
  (let [fmts (keys formatters)
        ;; the project's canonical formatting command decides between formatters
        by-command (some (fn [fmt] (when (get-in formatters [fmt :command]) fmt)) [:cljfmt :zprint])
        chosen (cond by-command by-command
                     (= 1 (count fmts)) (first fmts)
                     ;; several, no command to decide: documented rule — cljfmt (the community
                     ;; default), reported as ambiguous by `formwork doctor`
                     (seq fmts) :cljfmt)]
    (cond-> {}
      chosen (assoc :format/formatter chosen)
      (first (:format tasks)) (assoc :format/command (:command (first (:format tasks))))
      (first (:test tasks)) (assoc :test/command (:command (first (:test tasks)))))))

(defn attached-eval-wanted?
  "Has the user asked for attached evaluation where they can switch it on: FORMWORK_TOOLS, or else
   their own configuration? Reads no project file (cheap enough for every hook); whether it is on
   for a project is `(value config :tools)`, where a project's .formwork.edn can still leave it off."
  []
  (contains? (if-let [env (some-> (System/getenv "FORMWORK_TOOLS") str/trim not-empty)]
               (set (map kw (words env)))
               (or (:tools (from-file (read-user-config))) #{}))
             :attached-eval))

(defn resolve-config
  "{setting {:value v :source s}} for the project inventory `inv` (formwork.discovery) and the
   invocation options `opts`. :source is one of invocation, formwork (with :file), project,
   user, default. A value from .formwork.edn that runs project code carries :trusted-by
   (`trust-of`)."
  [inv opts]
  (let [project-file (get-in inv [:formwork-config :file])
        ;; a repository cannot switch on attached evaluation for its users (docs/attach.md)
        from-project-file (let [m (from-file (get-in inv [:formwork-config :config]))]
                            (cond-> m (contains? m :tools) (update :tools disj :attached-eval)))
        trust (delay (trust-of project-file))
        layers [[:invocation (from-invocation opts) nil]
                [:formwork from-project-file project-file]
                [:project (from-project inv) nil]
                [:user (from-file (read-user-config)) (user-config-file)]
                [:default defaults nil]]
        ;; .formwork.edn asks for automatic execution, and the user has not trusted it
        asks-trust? (fn [k source m] (and (= :formwork source) (needs-trust k) (runs-code? k (get m k))))
        untrusted? (fn [k source m] (and (asks-trust? k source m) (not @trust)))
        ks (distinct (concat (keys defaults) [:test/command :format/command :format/executable]))]
    (into {}
          (for [k ks
                :let [candidates (filter (fn [[_ m _]] (contains? m k)) layers)
                      [source m file] (first (remove (fn [[source m _]] (untrusted? k source m)) candidates))
                      refused (first (filter (fn [[source m _]] (untrusted? k source m)) candidates))]
                ;; a refused setting no other layer has (no default) is kept, without a value,
                ;; to say that it waits for consent
                :when (or source refused)]
            [k (cond-> (if source {:value (get m k) :source source} {:value nil :source :default})
                 file (assoc :file file)
                 (and source (asks-trust? k source m)) (assoc :trusted-by @trust)
                 (and refused (= :formwork (first refused)) (= refused (first candidates)))
                 (assoc :untrusted {:value (get from-project-file k) :file project-file}))]))))

(defn value [config k] (get-in config [k :value]))

(defn ambiguities
  "Choices the project leaves open that formwork decided by rule, as sentences."
  [inv]
  (let [fmts (:formatters inv)]
    (cond-> []
      (and (> (count fmts) 1) (not (some #(get-in fmts [% :command]) (keys fmts))))
      (conj (str "Both cljfmt (" (str/join ", " (get-in fmts [:cljfmt :evidence])) ") and zprint ("
                 (str/join ", " (get-in fmts [:zprint :evidence])) ") are configured and no formatting "
                 "command decides between them: cljfmt is used. Set {:format {:formatter :zprint}} in "
                 ".formwork.edn to choose zprint."))
      (> (count (:test (:tasks inv))) 1)
      (conj (str "Several test commands are declared (" (str/join ", " (map :source (:test (:tasks inv))))
                 "): the first is used.")))))
