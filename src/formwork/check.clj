(ns formwork.check
  "What should happen automatically whenever an agent changes a Clojure file:

     1. does the new text still read?           (formwork.repair/check, ~1 ms)
     2. if not, can it be repaired for certain? (closers re-inferred from indentation)
     3. which problems did the change introduce? (clj-kondo delta, ~10 ms)

   The result is a short note for the tool result — or nothing at all when everything is fine,
   so the common case costs no tokens."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [formwork.files :as files]
            [formwork.infer :as infer]
            [formwork.lint :as lint]
            [formwork.repair :as repair]))

(def clojure-file? files/clojure-file?)

(defn- lintable? [path]
  (contains? #{"clj" "cljs" "cljc" "bb"} (some-> (fs/extension (str path)) str/lower-case)))

(defn syntax
  "Step 1+2. Returns {:status :ok}, {:status :repaired :text … :summary …} or
   {:status :unreadable :error … :message … :refusal …}. `old-text`, the text before the change,
   keeps a repair from swallowing lines the change did not touch (formwork.repair/repair)."
  [text {:keys [repair? path old-text] :or {repair? true}}]
  (let [r (if repair?
            (repair/repair text path {:before old-text})
            (if-let [e (repair/check text path)] {:status :failed :error e} {:status :ok}))]
    (case (:status r)
      :ok r
      :repaired r
      :failed (cond-> {:status :unreadable :error (:error r) :why (:why r) :message (repair/describe (:error r))}
                (repair/describe-refusal r) (assoc :refusal (repair/describe-refusal r))))))

(defn repair-note
  "Tells the agent exactly what an automatic repair changed and shows the affected lines as
   they are now on disk - so that it neither has to re-read the file to trust the repair nor
   trips over the difference in a later exact-match edit."
  [text summary changes]
  (let [lines (str/split-lines text)
        shown (take 6 (distinct (map :line changes)))
        width (count (str (apply max 1 shown)))]
    (str "Unbalanced delimiters were fixed automatically to match the indentation — " summary
         ". " (if (= 1 (count shown)) "That line now reads" "Those lines now read") ":\n"
         (str/join "\n" (for [n shown] (format (str "%" width "d| %s") n (nth lines (dec n) ""))))
         (when (> (count (distinct (map :line changes))) 6)
           (str "\n(and " (- (count (distinct (map :line changes))) 6) " more lines)")))))

(defn diagnostics
  "Step 3. Actionable clj-kondo findings in `new-text` that `old-text` (nil for a new file)
   did not have."
  [{:keys [project path old-text new-text] :as opts}]
  (when (lintable? path)
    (let [before (when (and old-text (nil? (repair/check old-text path)))
                   (lint/lint-text old-text path project))
          after (lint/lint-text new-text path project)]
      (lint/actionable (lint/new-findings before after) (select-keys opts [:report])))))

(defn- formatter-layout?
  "Does the project's formatter lay the form around nesting note `m` out with the same
   disagreement? Then it is the project's layout, not a mistake. `layout` gives the formatter's
   layout of a text (nil when it cannot)."
  [layout text path m]
  (when layout
    (when-let [b (last (filter #(<= (:line %) (dec (:line m))) (infer/blocks text)))]
      (when-let [laid (layout (:text b))]
        (contains? (set (map :key (repair/indentation-mismatches laid path))) (:key m))))))

(defn change
  "Checks a proposed change of `path` from `old-text` (nil = new file) to `new-text`.

   Options: :project  project root or {:root :cache-dir} for cross-namespace diagnostics
            :repair?  attempt deterministic delimiter repair (default true)
            :lint?    report new diagnostics (default true)
            :report   which findings to report, by tier or level (formwork.lint; default
                      #{:broken :suspicious})
            :layout   a function from Clojure text to the project formatter's layout of it
                      (nil when it cannot tell): a nesting note is dropped when the formatter
                      lays the form out with the same disagreement
            :nesting? report nesting notes at all (default true)
            :display-path  how the notes name the file (default: `path`, which clj-kondo gets)

   Returns {:text      the text to write (repaired if needed)
            :status    :ok | :repaired | :unreadable | :skipped
            :note      text for the agent, or nil when there is nothing to say
            :findings  new diagnostics}"
  [{:keys [path display-path old-text new-text lint? layout nesting?] :or {lint? true nesting? true} :as opts}]
  (if-not (clojure-file? path)
    {:text new-text :status :skipped}
    (let [{:keys [status text summary message changes why refusal]} (syntax new-text opts)
          final (if (= :repaired status) text new-text)
          findings (when (and lint? (not= :unreadable status))
                     (diagnostics (assoc opts :new-text final)))
          ;; only report nesting/indentation disagreements the change introduced
          mismatches (when (and lint? nesting? (= :ok status))
                       (let [before (set (map :key (when old-text (repair/indentation-mismatches old-text path))))]
                         (seq (remove #(or (before (:key %)) (formatter-layout? layout final path %))
                                      (repair/indentation-mismatches final path)))))
          broken (count (filter #(= :broken (:tier %)) findings))
          parts [(case status
                   :repaired (repair-note text summary changes)
                   :unreadable (str "WARNING: this file does not read as Clojure — " message
                                    ". Nothing in it can be loaded until this is fixed."
                                    (when refusal (str "\n" refusal)))
                   nil)
                 (when mismatches
                   (str "Check the nesting — the code reads, but indentation and delimiters disagree: "
                        (str/join " Also: " (map :text (take 2 mismatches)))
                        (when (> (count mismatches) 2) (str " (and " (- (count mismatches) 2) " more places)"))))
                 (when (seq findings)
                   (str "clj-kondo found " (count findings) " new "
                        (if (pos? broken) "problem" "warning") (when (> (count findings) 1) "s")
                        " in " (or display-path path) ":\n" (lint/format-findings findings)))]]
      (cond-> {:text final
               :status status
               :findings (vec findings)
               :mismatches (vec mismatches)
               :note (when-let [ps (seq (remove nil? parts))] (str/join "\n" ps))}
        summary (assoc :summary summary)      ; what a repair changed
        why (assoc :why why)))))              ; why no repair was made
