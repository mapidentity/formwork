;; The delimiter repairs of the research, replayed on today's repair: for every repair after an
;; exact-text edit that was read one by one and judged RIGHT or WRONG, the file before the edits
;; of that turn and as they left it are rebuilt from the trace, repaired again with the text
;; before as evidence, and counted by what the repair does now.
;;
;;   bb --config bb.edn test/quality/repair_replay.clj RESEARCH
;;
;; RESEARCH is a clone of github.com/mapidentity/formwork-research (its results/ holds the traces
;; and, in results/repair-audit/, the three tables with the verdicts). The script reads them; it
;; runs nothing from them. A turn whose edits cannot be undone unambiguously is skipped.
(ns quality.repair-replay
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [formwork.repair :as repair]))

(defn- cells [line] (mapv str/trim (-> line str/trim (str/replace #"^\||\|$" "") (str/split #"\|"))))

(defn- rows
  "The judged repairs of one verdict table. Three layouts:
     | # | experiment | config | task | run | turn | tool | file | change | verdict | …
     | # | config | task | run | turn | tool | file | change | verdict | …   (experiment given)
     | # | task | run | turn | tool | file | change | kind | verdict | …     (experiment and config given)"
  [file exp cfg]
  (for [line (str/split-lines (slurp file))
        :when (re-find #"^\|\s*\d+\s*\|" line)
        :let [c (cells line)
              r (cond
                  cfg {:i (c 0) :exp exp :cfg cfg :task (str (c 1) "*") :run (c 2) :turn (c 3) :tool (c 4) :file (c 5)
                       :verdict (str/replace (get c 8 "") "*" "")}
                  exp {:i (c 0) :exp exp :cfg (c 1) :task (c 2) :run (c 3) :turn (c 4) :tool (c 5) :file (c 6) :verdict (get c 8 "")}
                  :else {:i (c 0) :exp (c 1) :cfg (c 2) :task (c 3) :run (c 4) :turn (c 5) :tool (c 6) :file (c 7) :verdict (get c 9 "")})]
        :when (#{"RIGHT" "WRONG"} (:verdict r))]
    (update r :turn parse-long)))

(defn- occurrences [^String s ^String sub]
  (loop [i (.indexOf s sub) n 0] (if (neg? i) n (recur (.indexOf s sub (int (inc i))) (inc n)))))

(defn- undo
  "The text before `edits` ([old new] in the order they were made), or nil when that is ambiguous."
  [text edits]
  (reduce (fn [t [old new]]
            (if (and t (seq new) (= 1 (occurrences t new)))
              (str/replace-first t new old)
              (reduced nil)))
          text (reverse edits)))

(defn- case-of
  "{:old :new :file} for one judged repair, or a keyword saying why it cannot be rebuilt."
  [results {:keys [exp cfg task run turn file]}]
  (if-let [trace (first (fs/glob results (str exp "/" cfg "/" task "/" run "/trace.jsonl")))]
    (let [calls (for [line (str/split-lines (slurp (str trace)))
                      :when (seq line)
                      :let [e (json/parse-string line true)
                            path (str (get-in e [:args :path]))]
                      :when (and (= "tool" (:type e)) (= "edit" (:name e)) (= turn (:turn e))
                                 (or (str/ends-with? path file) (str/ends-with? file path)))]
                  e)
          edits (vec (for [e calls :when (not (:error? e))]
                       [(str (get-in e [:args :oldText])) (str (get-in e [:args :newText]))]))
          pre (last (keep #(some (fn [d] (when (= "repaired" (:status d)) (:pre-text d))) (get-in % [:meta :check-detail])) calls))]
      (cond (nil? pre) :no-pre-text
            :else (if-let [old (undo pre edits)] {:old old :new pre :file file} :ambiguous)))
    :no-trace))

(defn -main [research]
  (let [results (str (fs/path research "results"))
        audit #(str (fs/path results "repair-audit" %))
        judged (filter #(= "edit" (:tool %))
                       (concat (rows (audit "standalone-67-repairs.md") nil nil)
                               (rows (audit "storefront-80-repairs.md") "e17-sf-dev" nil)
                               (rows (audit "heldout-26-repairs.md") "e18-sf-heldout" "check")))
        out (for [r judged
                  :let [c (case-of results r)]]
              (if (keyword? c)
                (assoc r :now c)
                (let [x (repair/repair (:new c) (:file c) {:before (:old c)})]
                  (assoc r :now (if (= :failed (:status x)) (:why x) (:status x))))))
        id #(str (first (str/split (:exp %) #"-")) "#" (:i %))]
    (println (count judged) "judged repairs after an exact-text edit")
    (doseq [[v rs] (sort-by key (group-by :verdict out))]
      (println (format "  %-5s %3d: %s" v (count rs) (pr-str (into (sorted-map) (frequencies (map :now rs)))))))
    (doseq [r out :when (= :swallows-untouched (:now r))]
      (println "  refused as swallowing untouched lines:" (id r) (:verdict r) (:file r)))))

(apply -main *command-line-args*)
