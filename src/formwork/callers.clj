(ns formwork.callers
  "What a change to one file breaks in the others: calls with a number of arguments the changed
   function no longer takes, uses of a var that is gone, renamed or private now.

   clj-kondo's findings in a file belong to its text and to the vars it uses, so a change to those
   vars gives other files findings that no change to these files would show as new. They are
   looked for only when the change touched what others can see of a public var (`changed-vars`),
   not when it changed a body. The files that mention such a var are then linted twice, next to
   the text before the change and next to the text after it, and the difference is what the
   change caused. A new var counts too: its caller may have been written first.

   Not seen: a changed return type, a namespace that is gone or renamed, a deleted file, and
   users in other modules of a monorepo."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [formwork.lint :as lint]))

(defn- interface
  "What other files can see of the vars in `definitions` (formwork.lint/definitions):
   {[lang ns name] #{shape ..}}, the public ones. A var may be defined more than once."
  [definitions]
  (reduce (fn [m {:keys [lang ns name private macro fixed-arities varargs-min-arity defined-by]}]
            (if (or private (= "clojure.core/declare" defined-by) (= "cljs.core/declare" defined-by))
              m
              (update m [lang ns name] (fnil conj #{}) [(boolean macro) (set fixed-arities) varargs-min-arity])))
          {} definitions))

(defn changed-vars
  "The public vars that only one of the definitions `before` and `after` has, or that they have
   with other arities, or as a macro in one and a function in the other: {ns #{name ..}}, nil
   when none."
  [before after]
  (let [was (interface before)
        now (interface after)]
    (not-empty
     (reduce (fn [m [_ ns name :as k]]
               (if (= (get was k) (get now k)) m (update m ns (fnil conj #{}) name)))
             {} (distinct (concat (keys was) (keys now)))))))

(defn- names-ns
  "A predicate: can a text that satisfies it require the namespace `ns`? It has the name, or the
   parts of it in a prefix list, `(:require (app [util :as u]))`."
  [ns]
  (let [dot (str/last-index-of ns ".")
        prefix (when dot (re-pattern (str "[(\\[]\\s*" (java.util.regex.Pattern/quote (subs ns 0 dot)) "\\s+[(\\[\\w]")))
        end (when dot (subs ns (inc dot)))]
    (fn [text]
      (or (str/includes? text ns)
          (and prefix (str/includes? text end) (re-find prefix text))))))

(defn- mentions
  "A predicate: can a text that satisfies it use one of `vars` ({ns #{name ..}})? It names the
   namespace and the var. Cheap, and generous: what it lets through is linted."
  [vars]
  (let [tests (mapv (fn [[ns names]] [(names-ns ns) names]) vars)]
    (fn [text]
      (some (fn [[ns? names]] (and (some #(str/includes? text %) names) (ns? text))) tests))))

(defn- mentioning
  "The `files` whose text (`text-of`) can use one of `vars`. Read side by side: on a project of
   thousands of files reading is what this check costs."
  [vars files text-of]
  (let [user? (mentions vars)
        threads (-> (.availableProcessors (Runtime/getRuntime)) (min 8) (max 1))]
    (->> (partition-all (max 50 (inc (quot (count files) threads))) files)
         (mapv (fn [part] (future (filterv #(some-> (text-of %) user?) part))))
         (into [] (mapcat deref)))))

(defn- by-file [findings] (group-by :filename findings))

(defn- at-start
  "The findings in `users` as the session found them: `text`, the changed file then, next to
   their texts then (`start-of`, nil for a file made since)."
  [text path users start-of project]
  (let [dir (fs/create-temp-dir {:prefix "formwork-"})]
    (try
      (let [texts (keep (fn [u] (when-let [t (start-of u)] [u t])) users)]
        (doseq [[u t] texts :let [f (fs/path dir u)]]
          (fs/create-dirs (fs/parent f))
          (spit (str f) t))
        (when (seq texts)
          (lint/lint-users text path (map first texts) project (str dir))))
      (finally (fs/delete-tree dir)))))

(defn broken
  "The problems a change of `path` caused in other files, [{:path p :findings [..]} ..], nil when
   none: what will not compile or run (formwork.lint/broken-types) and `:report` selects.

   :before, :after  the file's text before (empty for a new file) and after the change
   :start           its text when the session started, when that is known
   :vars            what changed (`changed-vars`)
   :files           the module's other files, relative to its root
   :text-of         a function from such a path to the file's text (nil when it is gone)
   :start-of        the same, for its text when the session started
   :project         see formwork.lint
   What the session's start had is not new, as for the changed file itself."
  [{:keys [path before after start vars files text-of start-of project report]}]
  (when-let [users (seq (mentioning vars files text-of))]
    (let [was (future (lint/lint-users before path users project))
          now (by-file (lint/lint-users after path users project))
          was (by-file @was)
          fresh (fn [& earlier]
                  (vec (for [u users
                             :let [found (->> (lint/new-findings (reduce lint/union-findings [] (map #(get % u) earlier)) (get now u))
                                              (filter (comp lint/broken-types keyword :type)))
                                   found (lint/actionable found {:report report})]
                             :when (seq found)]
                         {:path u :findings found})))
          found (fresh was)]
      (not-empty
       (if (and (seq found) (string? start) (not= start before))
         (fresh was (by-file (at-start start path (map :path found) start-of project)))
         found)))))

(def ^:private max-lines 12)

(defn note
  "Tells the agent what its change of `path` broke elsewhere (`broken`), or nil."
  [path broken]
  (when (seq broken)
    (let [all (for [{p :path fs :findings} broken, f fs] [p f])
          n (count all)
          left (drop max-lines all)]
      (str "clj-kondo found " n " new problem" (when (> n 1) "s") " in other files, caused by the change to " path ":\n"
           (str/join "\n" (for [[p f] (take max-lines all)] (str "  " p ":" (str/triml (lint/format-finding f)))))
           (when (seq left)
             (let [m (count (distinct (map first left)))]
               (str "\n  … and " (count left) " more in " m " file" (when (> m 1) "s"))))))))
