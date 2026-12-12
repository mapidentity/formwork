;; How well formwork locates a missing quote, measured: in every Clojure file under the given
;; directories (default: formwork's own sources), each string literal in turn loses one of its
;; two quotes, and the place formwork names is compared with the string that lost it.
;;
;;   bb --config bb.edn test/quality/runaway_strings.clj [DIR...]
;;
;; "reader" is the position in the reader's message (what formwork reported before it located
;; runaway strings); "formwork" is the position it reports now; "the string" means formwork
;; named a position inside the string that lost its quote. Cases where the file still reads
;; are skipped. The script reads the files; it runs nothing from them.
;;
;; The other side: the same files with one delimiter removed (up to 150 per file) must keep
;; being reported as delimiter errors, not put down to a quote; "blamed on a quote" counts the
;; cases where they are not.
(ns quality.runaway-strings
  (:require [babashka.fs :as fs]
            [formwork.infer :as infer]
            [formwork.repair :as repair]))

(defn- reader-line
  "The line the reader's own message pointed at (\"… at [r,c]\" when present, else its row)."
  [err]
  (or (some-> (re-find #"at \[(\d+),\d+\]" (str (:message err))) second parse-long)
      (get-in err [:reader-at :row])
      (:row err)))

(defn- position
  "1-based [row col] of an offset."
  [^String text offset]
  (let [before (subs text 0 offset)]
    [(inc (count (re-seq #"\n" before))) (- offset (.lastIndexOf before "\n"))]))

(defn- cases [^String text]
  (for [{:keys [s e unterminated?]} (infer/lex text)
        :when (and (not unterminated?) (> (- e s) 1))
        [where pos] [[:opening s] [:closing (dec e)]]
        :when (= \" (.charAt text pos))]
    {:where where
     :text (str (subs text 0 pos) (subs text (inc pos)))
     :line (first (position text pos))
     ;; the string from its opening (a regex from its #) to its closing quote
     :span [(position text (if (and (pos? s) (= \# (.charAt text (dec s)))) (dec s) s)) (position text (dec e))]}))

(defn- inside? [{[from to] :span} row col]
  (and row col (not (neg? (compare [row col] from))) (not (pos? (compare [row col] to)))))

(let [dirs (or (seq *command-line-args*) ["src"])
      files (for [d dirs, f (fs/glob d "**.{clj,cljc,cljs,bb}")] (str f))
      results (vec (for [f files
                         :let [text (slurp f)]
                         :when (nil? (repair/check text f))
                         c (cases text)
                         :let [err (repair/check (:text c) f)]
                         :when err]
                     (-> (dissoc c :text)
                         (assoc :reader (reader-line err) :formwork (:row err)
                                :exact? (inside? c (:row err) (:col err))
                                :located? (= :string (:kind err))))))
      n (count results)
      pct (fn [pred] (format "%5.1f%%" (* 100.0 (/ (count (filter pred results)) (max 1 n)))))
      near (fn [k] #(and (k %) (<= (abs (- (:line %) (k %))) 2)))]
  (println (count files) "files," n "cases (one quote removed)")
  (println "                    on the line   within 2 lines   at the string")
  (println "  reader message:   " (pct #(= (:line %) (:reader %))) "       " (pct (near :reader)))
  (println "  formwork:         " (pct #(= (:line %) (:formwork %))) "       " (pct (near :formwork)) "         " (pct :exact?))
  (println "  formwork located a runaway string in" (pct :located?) "of the cases"))

(let [dirs (or (seq *command-line-args*) ["src"])
      results (for [d dirs, f (fs/glob d "**.{clj,cljc,cljs,bb}")
                    :let [f (str f), text (slurp f)]
                    :when (nil? (repair/check text f))
                    {:keys [s]} (take 150 (filter #(#{:open :close} (:t %)) (infer/lex text)))
                    :let [err (repair/check (str (subs text 0 s) (subs text (inc s))) f)]
                    :when err]
                (= :string (:kind err)))]
  (println (count results) "cases (one delimiter removed): blamed on a quote" (count (filter true? results))))
