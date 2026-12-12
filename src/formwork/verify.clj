(ns formwork.verify
  "Automatic verification after a change: run the project's tests when files have changed since
   they last ran, and tell the agent only what it does not know yet.

   The agent gets the answer to the question it would ask next (does it load? do the tests
   pass? what did I break?) without spending a turn on asking, and without the same failure
   report being repeated after every edit:

     all pass            one line
     failures            totals, which tests are newly failing / now passing, and the details of
                         failing assertions the agent has not been shown yet (at most three)
     nothing changed     one line naming the tests that still fail
     does not load       the compiler's message
     hangs               the watchdog's report (see resources/formwork/test_guard.clj)

   This namespace is pure: callers run the tests and keep the state between calls
   ({:names :keys :shown}, see `report`)."
  (:require [clojure.string :as str]
            [formwork.testout :as testout]))

(def max-details 3)
(def intro "Tests were run automatically after your changes")

(defn block-key
  "Identity of a failing assertion across runs: its condensed report without line numbers
   (they shift with every edit above them), generated symbol numbers and object hashes."
  [block]
  (-> block
      (str/replace #":\d+\)" ")")
      (str/replace #"(fn|eval|p\d+)__\d+" "$1")
      (str/replace #" 0x[0-9a-f]+" "")))

(def ^:private subset-flag
  #"(?:^|\s)(?:-n|-v|-i|-e|-r|--namespace|--var|--include|--exclude|--namespace-regex)(?:\s|$)")

(defn full-suite-command?
  "Is this shell command a run of the whole test suite (`clojure -M:test`, `bb test` or one of
   the project's own test commands, with nothing that selects a part of it)?"
  [command & [project-commands]]
  (let [command (str command)]
    (boolean
     (or (some (fn [pc]
                 (when-not (str/blank? pc)
                   (when-let [i (str/index-of command pc)]
                     (let [after (subs command (+ i (count pc)))
                           args (first (str/split after #"[|;&\n]"))]
                       (and (not (re-find subset-flag args))
                            (not (re-find #"^\S" args)))))))
               project-commands)
         (when-let [[_ rest-of-command] (re-find #"clojure\s+-[MX]:\S*test\S*([^|;&\n]*)" command)]
           (not (re-find subset-flag rest-of-command)))
         (when-let [[_ rest-of-command] (re-find #"(?:^|[\s;&|(])bb\s+(?:run\s+)?test\b([^|;&\n]*)" command)]
           (and (not (re-find subset-flag rest-of-command))
                (not (re-find #"\S" (str/replace rest-of-command #"\s*\d?>&?\s*\S+" "")))))))))

(defn seen-run
  "What a test report the agent has seen (raw runner output or a condensed report, possibly
   cut off by `| tail`) says about the state it knows: {:names :keys :shown}, or nil when the
   text holds no test summary."
  [text]
  (let [text (str text)
        summary (or (testout/summary text)
                    (when-let [[_ f e] (re-find #": (\d+) failures, (\d+) errors\." text)]
                      {:failures (parse-long f) :errors (parse-long e)})
                    (when (re-find #"Ran \d+ tests containing \d+ assertions: all passed\." text)
                      {:failures 0 :errors 0}))]
    (when summary
      (let [blocks (testout/failing-blocks text)
            all-visible? (= (count blocks) (+ (:failures summary) (:errors summary)))]
        ;; with only part of the report visible, which tests failed is unknown
        {:names (when all-visible? (vec (distinct (keep testout/block-name blocks))))
         :keys (set (map block-key blocks))
         :shown (set (map block-key blocks))}))))

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn report
  "Builds the note for the agent from the runner output and what it already knows (`prev`:
   :names :keys :shown of the last completed run it saw). Returns {:status :note} plus the new
   :names :keys :shown when the run completed. opts: :timed-out? :deadline-s"
  [out prev {:keys [timed-out? deadline-s exit]}]
  (let [{:keys [text summary pass? stopped? blocks stop-report]} (testout/compact out {:max-blocks max-details :exit exit})
        names (vec (distinct (keep testout/block-name blocks)))
        fresh (remove #(contains? (:keys prev) (block-key %)) blocks)       ; new or changed failures
        unseen (remove #(contains? (:shown prev) (block-key %)) blocks)     ; details never shown
        details (take max-details (if (seq fresh) fresh (when (empty? (:shown prev)) unseen)))
        rest-n (- (count blocks) (count details))
        detail-text (when (seq details)
                      (str "\n\n" (str/join "\n\n" details)
                           (when (pos? rest-n)
                             (str "\n\n… and " (plural rest-n "more failing assertion")
                                  (when (seq fresh)
                                    (let [old (- (count blocks) (count fresh))]
                                      (when (pos? old) (str ", " old " of them unchanged"))))
                                  "."))))]
    (cond
      stopped?
      {:status :stopped
       :note (str intro " and did not finish." detail-text "\n\n" stop-report)}

      timed-out?
      {:status :timeout
       :note (str intro " and did not finish" (when deadline-s (str " within " deadline-s " seconds")) ".")}

      (and pass? (nil? summary))
      {:status :pass :names [] :keys #{} :shown #{}
       :note (str intro ": the test command passed.")}

      (and (nil? summary) (seq blocks))
      {:status :fail :names names :keys (set (map block-key blocks)) :shown (set (map block-key details))
       :note (str intro ": the test command failed." detail-text)}

      (nil? summary)
      {:status :load-error
       :note (str intro ", but the code does not load:\n"
                  (str/replace-first text #"^The tests did not run to completion:\n" ""))}

      pass?
      {:status :pass :names [] :keys #{} :shown #{} :summary summary
       :note (format "%s: all %d pass (%s)." intro (:tests summary) (plural (:assertions summary) "assertion"))}

      :else
      (let [before (:names prev)
            newly (when before (remove (set before) names))
            fixed (when before (remove (set names) before))
            same? (and before (empty? fresh) (= (set names) (set before))
                       (= (count blocks) (count (:keys prev))))
            counts (format "%s, %s in %d of %s"
                           (plural (:failures summary) "failure") (plural (:errors summary) "error")
                           (count names) (plural (:tests summary) "test"))
            delta (remove nil? [(when (seq newly) (str "newly failing: " (str/join ", " newly)))
                                (when (seq fixed) (str "now passing: " (str/join ", " fixed)))])
            block-keys (set (map block-key blocks))]
        {:status :fail :names names :keys block-keys :summary summary
         :shown (into (if (seq fresh) (set (filter block-keys (:shown prev))) (set (:shown prev)))
                      (map block-key details))
         :note (if same?
                 (str intro ": no change - still " counts " (" (str/join ", " names) ")." detail-text)
                 (str intro ": " counts
                      (when (seq delta) (str " (" (str/join "; " delta) ")"))
                      "." detail-text))}))))
