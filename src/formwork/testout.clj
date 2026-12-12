(ns formwork.testout
  "Condenses clojure.test runner output to what is needed to act on it: the summary and, for
   each failing assertion, its location, expected/actual and (for errors) the exception with
   the stack frames that belong to the project."
  (:require [clojure.string :as str]))

(def ^:private block-start #"^(FAIL|ERROR) in \(")
(def ^:private stopped-re #"^TEST (STALLED|TIMED OUT) in ")
(def ^:private summary-re #"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.")
(def ^:private noise-frame #"^\s*(?:at )?(?:clojure\.|java\.|jdk\.|sun\.|cognitect\.|kaocha\.|nrepl\.|user\$eval|sci\.|babashka\.)")
;; JVM frames (`at ns$fn.invoke (file.clj:12)`, `ns$fn.invoke (file.clj:12)`) and Babashka's
;; (`  demo.core/boom    - src/demo/core.clj:7:3`)
(def ^:private stack-frame
  #"^\s+(?:at )?[\w.$-]+(?:/[\w.$<>-]+)?\.?\w* \(.+:\d+\)\s*$|^\s+\.\.\.\s*$|^\s+\S+\s+- \S.*:\d+(?::\d+)?\s*$")

(def ^:private kaocha-summary-re
  #"(\d+) tests?, (\d+) assertions?, (?:(\d+) errors?, )?(?:(\d+) pending, )?(\d+) failures?\.")

(defn summary [out]
  (if-let [[_ t a f e] (re-find summary-re out)]
    {:tests (parse-long t) :assertions (parse-long a) :failures (parse-long f) :errors (parse-long e)}
    (when-let [[_ t a e _ f] (re-find kaocha-summary-re out)]
      {:tests (parse-long t) :assertions (parse-long a) :failures (parse-long f) :errors (parse-long (or e "0"))})))

(defn- blocks
  "Splits the report into FAIL/ERROR blocks (vectors of lines)."
  [lines]
  (loop [ls lines, current nil, acc []]
    (if-let [l (first ls)]
      (cond
        (re-find block-start l) (recur (rest ls) [l] (cond-> acc current (conj current)))
        (and current (re-find #"^(Testing |Ran \d+ tests)" l))
        (recur (rest ls) nil (conj acc current))
        current (recur (rest ls) (conj current l) acc)
        :else (recur (rest ls) nil acc))
      (cond-> acc current (conj current)))))

(defn- clip-line [l n]
  (if (> (count l) n) (str (subs l 0 n) " …") l))

(defn- condense-block [block {:keys [max-lines line-width] :or {max-lines 14 line-width 400}}]
  (let [error? (str/starts-with? (first block) "ERROR")
        body (->> (rest block)
                  (remove str/blank?)
                  ;; drop framework stack frames, keep the project's own
                  (remove #(and (re-find stack-frame %) (re-find noise-frame %))))
        body (if error?
               (let [[head frames] (split-with #(not (re-find stack-frame %)) body)]
                 (concat head (take 4 frames)))
               body)
        kept (take max-lines body)]
    (str/join "\n" (concat [(first block)]
                           (map #(clip-line % line-width) kept)
                           (when (> (count body) max-lines) ["  …"])))))

(defn- load-failure
  "When there is no summary the run died before or while loading: keep the error message."
  [lines]
  (let [useful (->> lines
                    (remove #(re-find #"^Full report at:|^/tmp/clojure-.*\.edn$|^\s*$|^Running tests in |^Testing \S+$" %))
                    (remove #(and (re-find stack-frame %) (re-find noise-frame %))))]
    (str/join "\n" (take-last 25 useful))))

(defn block-name
  "Test name of a FAIL/ERROR block, e.g. \"add-item-test\"."
  [block-text]
  (second (re-find #"^(?:FAIL|ERROR) in \(([^)]+)\)" block-text)))

(defn failing-blocks
  "The condensed FAIL/ERROR blocks found in `text` (raw runner output or a condensed report)."
  [text & [opts]]
  (->> (blocks (str/split-lines (str text)))
       (mapv #(condense-block (vec (take-while (fn [l] (not (re-find #"^… and \d+ more failing" l))) %)) opts))))

(defn compact
  "Returns {:text condensed-report :summary {...}|nil :pass? bool :blocks [condensed block ...]}
   (:blocks holds every failing assertion, :text at most :max-blocks of them). `:exit` is the
   exit status of the test command when known: a command whose output holds no clojure.test
   summary (another runner, a wrapper script) is judged by it."
  [out & [{:keys [max-blocks exit] :or {max-blocks 8} :as opts}]]
  (let [out (str out)
        lines (str/split-lines out)
        s (summary out)
        bs (blocks lines)]
    (cond
      ;; stopped by formwork's watchdog (resources/formwork/test_guard.clj): its report is
      ;; already condensed; keep it whole, after the failures seen before the hang
      (some #(re-find stopped-re %) lines)
      (let [[before report] (split-with #(not (re-find stopped-re %)) lines)]
        {:text (str/join "\n\n" (concat (map #(condense-block % opts) (take 4 (blocks before)))
                                        [(str/join "\n" (take 40 report))]))
         :blocks (mapv #(condense-block % opts) (blocks before))
         :stop-report (str/join "\n" (take 40 report))
         :summary nil :pass? false :stopped? true})

      (and (nil? s) (= 0 exit))
      {:text "The test command succeeded (its output has no clojure.test summary to read)." :summary nil :pass? true}

      (and (nil? s) exit (seq bs))
      {:text (str "The test command failed (exit " exit "):\n\n"
                  (str/join "\n\n" (map #(condense-block % opts) (take max-blocks bs))))
       :blocks (mapv #(condense-block % opts) bs) :summary nil :pass? false}

      (nil? s)
      {:text (str "The tests did not run to completion:\n" (load-failure lines)) :summary nil :pass? false}

      (and (zero? (:failures s)) (zero? (:errors s)))
      {:text (format "Ran %d tests containing %d assertions: all passed." (:tests s) (:assertions s))
       :summary s :pass? true}

      :else
      {:text (str (format "Ran %d tests containing %d assertions: %d failures, %d errors.\n\n"
                          (:tests s) (:assertions s) (:failures s) (:errors s))
                  (str/join "\n\n" (map #(condense-block % opts) (take max-blocks bs)))
                  (when (> (count bs) max-blocks)
                    (str "\n\n… and " (- (count bs) max-blocks)
                         " more failing assertions (run one namespace or test to see them).")))
       :blocks (mapv #(condense-block % opts) bs)
       :summary s :pass? false})))
