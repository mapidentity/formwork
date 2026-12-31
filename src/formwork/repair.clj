(ns formwork.repair
  "Delimiter checking and conservative, deterministic repair.

   `check` answers: does this text read as Clojure, and if not, where exactly is the problem?
   `repair` fixes unbalanced closing delimiters by inferring them from indentation
   (formwork.infer) — but only when the text does not read at all, and only by rewriting
   closing delimiters at the ends of lines. Code that already reads is never changed."
  (:require [clojure.string :as str]
            [edamame.core :as e]
            [formwork.infer :as infer]))

(def ^:private reader-opts
  {:all true
   :read-cond :allow
   :readers (fn [_tag] identity)   ; unknown tagged literals are fine
   :auto-resolve name
   ;; keep `sym distinct from 'sym, as the real reader does (#{'require `require} is valid)
   :syntax-quote {:resolve-symbol (fn [sym] (if (namespace sym) sym (symbol "syntax-quoted" (name sym))))}})

(defn- platforms
  "Reader-conditional feature sets to read with. Every branch is scanned for balanced
   delimiters whichever platform is selected, so one platform is enough for delimiter errors."
  [filename]
  (case (some-> filename str (str/split #"\.") last str/lower-case)
    "cljs" [#{:cljs}]
    "bb" [#{:bb :clj}]
    "cljd" [#{:cljd}]
    [#{:clj}]))

(defn- error-map [ex]
  (let [d (ex-data ex)
        msg (str (ex-message ex))]
    (if (= :edamame/error (:type d))
      (cond-> {:kind (if (or (contains? d :edamame/opened-delimiter)
                             (contains? d :edamame/expected-delimiter)
                             (re-find #"(?i)unmatched delimiter|EOF while reading" msg))
                       :delimiter
                       :syntax)
               :message msg
               :row (:row d)
               :col (:col d)}
        (:edamame/opened-delimiter d)
        (assoc :opened (merge {:delimiter (:edamame/opened-delimiter d)}
                              (select-keys (:edamame/opened-delimiter-loc d) [:row :col])))
        (:edamame/expected-delimiter d)
        (assoc :expected (:edamame/expected-delimiter d)))
      {:kind :syntax :message msg})))

(defn- foreign-literal-hint
  "Character literals written the way other languages write them - `'['`, `'('`, `'\"'` - are
   read by Clojure as a quote followed by an opening delimiter, so the reader reports a
   delimiter error somewhere else entirely. Balancing delimiters would hide the real mistake."
  [^String text]
  (let [m (re-matcher #"'([\[\](){}\"])'" text)
        text-spans (keep (fn [{:keys [t s e]}] (when (#{:string :comment} t) [s e])) (infer/lex text))
        in-text? (fn [i] (some (fn [[s e]] (and (<= s i) (< i e))) text-spans))]
    (loop []
      (when (.find m)
        (if (in-text? (.start m))
          (recur)
          {:literal (.group m) :char (.group m 1)
           :hint (str "`" (.group m) "` is not a character literal in Clojure; characters are written with a "
                      "backslash: `\\" (.group m 1) "`")})))))

(defn- codeness
  "How much `c` (the text of a string token, or the text between two) reads like code rather
   than prose, from -1 to 1: delimiters and lines that open a form count for code, words in
   sentences against it."
  [^String c]
  (if (str/blank? c)
    0.0
    (let [delims (count (re-seq #"[()\[\]{}]" c))
          form-lines (count (re-seq #"\n[ \t]*[(\[{]" c))
          prose (count (re-seq #"[A-Za-z][,.:!?'] |[a-z] [a-z]+ [a-z]" c))]
      (max -1.0 (min 1.0 (/ (- (+ delims (* 3 form-lines)) prose) 3.0))))))

(def ^:private flip-threshold
  "How strongly the strings before the reader's stop must read as flipped (code inside, prose
   between) before an error in a file whose quotes do pair up is put down to a quote. At 3, none
   of 9,694 files with one delimiter removed (formwork's and clj-kondo's sources) was blamed on a
   quote; 4 leaves room."
  4.0)

(defn runaway-string
  "The string token where the pairing of quotes most likely goes wrong, as {:row :col :regex?}
   (1-based), or nil. From that point on the reader takes code for string and string for code,
   and reports a place further down: at the end of the file, or at code that does not read
   (a `;` in former string text starts a comment, a `: ` is an invalid token).

   The point is where the token texts change from prose to code: before it, string tokens hold
   text and the gaps between them code; after it the other way round. With an odd number of
   quotes it is the best such point; with an even number (a later quote swallowed, the pairing
   back in step) only one that reads as flipped up to `limit`, the reader's stop, by
   `flip-threshold`. Measured on files with one quote of one string removed
   (test/quality/runaway_strings.clj)."
  [^String text & [limit]]
  (let [toks (filterv #(= :string (:t %)) (infer/lex text))
        odd? (some :unterminated? toks)
        inner (fn [{:keys [s e]}] (codeness (subs text (min (inc s) e) (max (min (inc s) e) (dec e)))))
        gap (fn [i] (codeness (subs text (if (zero? i) 0 (:e (toks (dec i)))) (:s (toks i)))))
        ks (filterv #(or (nil? limit) (<= (:s (toks %)) limit)) (range (count toks)))
        at (fn [k]
             (let [{:keys [s line col]} (toks k)
                   regex? (and (pos? s) (= \# (.charAt text (dec s))))]
               {:row (inc line) :col (if regex? col (inc col)) :regex? regex?}))]
    (cond
      (empty? ks) nil

      odd?
      (let [content (mapv inner toks)
            gaps (mapv gap (range (count toks)))
            prefix (fn [v] (vec (reductions + 0.0 v)))
            pc (prefix content), pg (prefix gaps)
            total-c (peek pc), total-g (peek pg)
            ;; strings before k are text, from k on code; gaps up to k are code, after it text
            score (fn [k] (+ (- (pc k)) (- total-c (pc k)) (pg (inc k)) (- (- total-g (pg (inc k))))))]
        (at (reduce (fn [a b] (if (> (score b) (score a)) b a)) ks)))

      limit
      ;; the strings from k up to the reader's stop read as flipped: code inside, prose between
      (let [flipped (mapv #(- (inner (toks %)) (gap %)) ks)
            [best k] (reduce (fn [[best k sum] i]
                               (let [sum (+ sum (flipped i))]
                                 (if (>= sum best) [sum i sum] [best k sum])))
                             [0.0 nil 0.0]
                             (range (dec (count ks)) -1 -1))]
        (when (and k (>= best flip-threshold)) (at (ks k)))))))

(defn- offset-of
  "Offset of 1-based row/col in text."
  [^String text row col]
  (loop [i 0, r 1]
    (if (= r row)
      (min (count text) (+ i (max 0 (dec (or col 1)))))
      (let [k (.indexOf text "\n" (int i))]
        (if (neg? k) (count text) (recur (inc k) (inc r)))))))

(defn- line-at [^String text row]
  (let [l (nth (str/split-lines text) (dec row) "")
        l (str/trim l)]
    (if (> (count l) 60) (str (subs l 0 57) "...") l)))

(defn- locate-string
  "A reader error in text with an odd number of quotes: located where the quotes most likely
   stop pairing up. Other errors are returned as they are."
  [err ^String text]
  (if-let [{:keys [row col regex?]} (runaway-string text (when (:row err) (offset-of text (:row err) (:col err))))]
    (assoc err
           :kind :string
           :row row :col col
           :reader-at (select-keys err [:row :col])
           :hint (str "a quote is missing or one too many, most likely in the "
                      (if regex? "regex" "string") " at " row ":" col " (`" (line-at text row) "`)"))
    err))

(defn- bad-regex
  "The first regex literal in `text` that does not compile, as {:row :col :message}."
  [^String text]
  (some (fn [{:keys [s e line col]}]
          (when (and (pos? s) (= \# (.charAt text (dec s))) (< (inc s) e))
            (let [r (try (re-pattern (subs text (inc s) (dec e)))
                         (catch Exception ex
                           {:row (inc line) :col col
                            :message (str "invalid regex: " (first (str/split-lines (str (ex-message ex)))))}))]
              (when (map? r) r))))
        (filter #(= :string (:t %)) (infer/lex text))))

(def ^:private max-nesting
  "Delimiter nesting deeper than this is refused before a reader recurses into it. A reader on
   the JVM overflows its stack around 10,000 levels; Jolt has a much deeper stack and walks on
   until its own limit or EOF, so checking the depth makes both runtimes agree."
  4096)

(defn- nesting-problem
  "A :syntax problem when `text` opens more than `max-nesting` delimiters at once, else nil."
  [^String text]
  (loop [toks (seq (infer/lex text)), depth 0]
    (when-let [tok (first toks)]
      (case (:t tok)
        :open (let [d (inc depth)]
                (if (> d max-nesting)
                  {:kind :syntax :message "the code is nested too deeply to read"
                   :row (inc (:line tok)) :col (inc (:col tok))}
                  (recur (next toks) d)))
        :close (recur (next toks) (max 0 (dec depth)))
        (recur (next toks) depth)))))

(defn check
  "Returns nil when `text` reads as Clojure/EDN. Otherwise a map
     {:kind    :delimiter | :string | :syntax
      :message reader message
      :row :col              position of the error (1-based)
      :opened {:delimiter \"(\" :row r :col c}   for delimiter errors: the form left open
      :expected \")\"
      :hint    likely real cause, when the reader's message is misleading
      :reader-at {:row :col}  for :string, where the reader stopped (row/col: where the
                              runaway string starts)}
   `filename` (optional) selects the reader-conditional platforms by extension."
  ([text] (check text nil))
  ([text filename]
   (or (nesting-problem text)
       (some (fn [features]
               (try
                 (e/parse-string-all text (assoc reader-opts :features features))
                 nil
                 (catch clojure.lang.ExceptionInfo ex
                   ;; a foreign character literal explains the error, unless the quotes do not
                   ;; pair up for another reason: `'"'` is itself an unpaired quote
                   (let [foreign (foreign-literal-hint text)
                         located (when-not (= "\"" (:char foreign)) (locate-string (error-map ex) text))]
                     (cond
                       (= :string (:kind located)) located
                       foreign (assoc (error-map ex) :hint (:hint foreign))
                       :else (error-map ex))))
                 (catch Exception ex
                   (let [err {:kind :syntax :message (first (str/split-lines (or (ex-message ex) (str (class ex)))))}
                         located (locate-string err text)]
                     (if (= :string (:kind located))
                       located
                       (merge err (bad-regex text)))))))
             (platforms filename)))))

(defn describe
  "One-line human/model readable description of a `check` result."
  [{:keys [kind message row col opened hint reader-at]}]
  (if (= :string kind)
    (str "string quotes do not pair up: " hint
         (when (:row reader-at) (str " (the reader stopped at " (:row reader-at) ":" (:col reader-at) ")")))
    (str (if (= :delimiter kind) "unbalanced delimiters: " "syntax error: ")
         (first (str/split-lines (str message)))
         (when (and row col (not (re-find #"\[at line|at \[" (str message))))
           (str " at " row ":" col))
         (when (and opened (:row opened) (not (str/includes? (str message) "to match")))
           (str " (`" (:delimiter opened) "` opened at " (:row opened) ":" (:col opened) " is never closed)"))
         (when hint (str ". Likely cause: " hint)))))

;; ---------------------------------------------------------------------------------------
;; Block-scoped repair.
;;
;; Inferring closers from indentation over a whole file would also "fix" healthy forms whose
;; indentation happens to disagree with their (valid) delimiters — silently changing their
;; meaning. We therefore work per top-level block: a block that reads on its own is kept
;; byte-for-byte; only blocks that do not read are re-inferred (see formwork.infer).

(defn- analysed-blocks [text filename]
  (mapv (fn [b]
          (let [reads? (nil? (check (:text b) filename))]
            (assoc b :reads? reads? :inferred (infer/infer (:text b)))))
        (infer/blocks text)))

(defn- describe-change [{:keys [line added removed]}]
  (str "line " line ": "
       (str/join ", " (remove nil? [(when removed (str "removed `" removed "`"))
                                    (when added (str "added `" added "`"))]))))

;; ---------------------------------------------------------------------------------------
;; Lines the change did not touch.
;;
;; Indentation is good evidence for the lines an agent just wrote next to code that was there
;; before: the old lines sit where they belong. It is bad evidence for old lines the agent has
;; not dealt with yet. An agent that replaces the first line of a multi-line form with a
;; complete new one, and leaves the old continuation lines to delete in its next step, leaves
;; those lines indented for a form that is gone. Inferring from them reopens the agent's new
;; form and swallows the leftovers: the result reads, and means something nobody wrote.
;; So a repair is refused when it would put a line the change did not touch inside a form the
;; change wrote complete (opened and closed it), unless the line was inside a form with the same
;; head and name before. Replayed on 124 judged repairs of the research and one field report:
;; it refuses 4 of 12 wrong repairs and none of 113 right ones (docs/DESIGN.md).

(defn- clip [s n] (let [s (str/trim (str s))] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(def ^:private lcs-cells
  "Above this many line pairs between the common start and end of two texts, the lines between
   are taken as changed rather than matched (a longest common subsequence costs time and memory
   in proportion)."
  250000)

(defn- untouched-lines
  "{new-line old-line}, 0-based, for the lines of `new` that the change from `old` left as they
   were: the common first and last lines, and a longest common subsequence of the lines between."
  [^String old ^String new]
  (let [a (str/split old #"\n" -1)
        b (str/split new #"\n" -1)
        n (count a) m (count b)
        p (loop [k 0] (if (and (< k n) (< k m) (= (a k) (b k))) (recur (inc k)) k))
        s (loop [k 0] (if (and (< (+ p k) n) (< (+ p k) m) (= (a (- n 1 k)) (b (- m 1 k)))) (recur (inc k)) k))
        am (subvec a p (- n s))
        bm (subvec b p (- m s))
        x (count am) y (count bm)
        middle (when (and (pos? x) (pos? y) (<= (* x y) lcs-cells))
                 (let [w (inc y)
                       t (long-array (* (inc x) w))
                       at (fn [i j] (aget t (+ (* i w) j)))]
                   (doseq [i (range (dec x) -1 -1) j (range (dec y) -1 -1)]
                     (aset t (+ (* i w) j) (long (if (= (am i) (bm j))
                                                   (inc (at (inc i) (inc j)))
                                                   (max (at (inc i) j) (at i (inc j)))))))
                   (loop [i 0 j 0 acc {}]
                     (cond (or (>= i x) (>= j y)) acc
                           (= (am i) (bm j)) (recur (inc i) (inc j) (assoc acc (+ p j) (+ p i)))
                           (>= (at (inc i) j) (at i (inc j))) (recur (inc i) j acc)
                           :else (recur i (inc j) acc)))))]
    (merge (into {} (map (juxt identity identity)) (range p))
           (into {} (map (fn [k] [(- m 1 k) (- n 1 k)])) (range s))
           middle)))

(defn- code-tokens
  "The tokens of `text` except whitespace and comments; an opening delimiter carries :head and
   :name, the texts of the first two tokens inside it (`defn` and `total` of `(defn total`)."
  [^String text]
  (let [code (filterv #(not (#{:ws :nl :comment} (:t %))) (infer/lex text))
        token-text (fn [t] (when t (if (#{:open :close} (:t t)) (str (:ch t)) (subs text (:s t) (:e t)))))]
    (vec (map-indexed (fn [k t]
                        (if (= :open (:t t))
                          (assoc t :head (token-text (get code (inc k))) :name (token-text (get code (+ k 2))))
                          t))
                      code))))

(defn- enclosing
  "{line [opener ..]}: for each line whose first token is not a closing delimiter, the forms
   around that token, outermost first. For text that reads."
  [tokens]
  (loop [ts tokens, stack [], seen #{}, acc {}]
    (if-let [{:keys [line t] :as tok} (first ts)]
      (let [acc (if (or (seen line) (= :close t)) acc (assoc acc line stack))
            seen (conj seen line)]
        (case t
          :open (recur (rest ts) (conj stack tok) seen acc)
          :close (recur (rest ts) (if (seq stack) (pop stack) stack) seen acc)
          (recur (rest ts) stack seen acc)))
      acc)))

(def ^:private closer-of {\( \) \[ \] \{ \}})

(defn- written-complete
  "The openers, as [line col], that lie on changed lines and are closed within the same run of
   changed lines: the forms the change wrote complete."
  [tokens changed?]
  (loop [ts tokens, stack [], prev nil, acc #{}]
    (if-let [{:keys [line] :as tok} (first ts)]
      (if-not (changed? line)
        (recur (rest ts) [] line acc)
        (let [stack (if (and prev (some #(not (changed? %)) (range (inc prev) line))) [] stack)]
          (case (:t tok)
            :open (recur (rest ts) (conj stack tok) line acc)
            :close (if (and (seq stack) (= (:ch tok) (closer-of (:ch (peek stack)))))
                     (recur (rest ts) (pop stack) line (conj acc [(:line (peek stack)) (:col (peek stack))]))
                     (recur (rest ts) stack line acc))
            (recur (rest ts) stack line acc))))
      acc)))

(defn- swallowed
  "When `fixed` (the repair of `new`, which a change made from `old`) puts lines the change did
   not touch inside a form the change wrote complete, and they were not inside a form with the
   same head and name in `old`: {:lines [n ..] :form {:line n :text s}}, 1-based. Else nil.
   `in-scope?` limits the check to the lines (0-based) of the re-inferred blocks."
  [old new fixed in-scope?]
  (let [u (untouched-lines old new)
        new->old u
        old->new (into {} (map (fn [[k v]] [v k])) u)
        complete (written-complete (code-tokens new) #(not (contains? new->old %)))
        before (enclosing (code-tokens old))
        after (enclosing (code-tokens fixed))
        id-old (fn [o] (if-let [i (old->new (:line o))] [:kept i (:col o)] [:written (:ch o) (:head o) (:name o)]))
        id-new (fn [o] (if (contains? new->old (:line o)) [:kept (:line o) (:col o)] [:written (:ch o) (:head o) (:name o)]))
        hits (for [[i j] (sort new->old)
                   :when (and (in-scope? i) (contains? after i) (contains? before j))
                   :let [was (set (map id-old (before j)))
                         form (some #(when (and (complete [(:line %) (:col %)]) (not (was (id-new %)))) %)
                                    (after i))]
                   :when form]
               [i form])]
    (when-let [[[_ form]] (seq hits)]
      (let [line (nth (str/split new #"\n" -1) (:line form) "")]
        {:lines (vec (for [[i f] hits :when (= f form)] (inc i)))
         :form {:line (inc (:line form))
                :text (clip (subs line (min (:col form) (count line))) 40)}}))))

(defn- line-list [ns]
  (let [ns (vec (distinct ns))
        contiguous? (= ns (vec (range (first ns) (inc (peek ns)))))]
    (cond (= 1 (count ns)) (str "line " (first ns))
          contiguous? (str "lines " (first ns) "–" (peek ns))
          (> (count ns) 4) (str "lines " (str/join ", " (take 4 ns)) " and " (- (count ns) 4) " more")
          :else (str "lines " (str/join ", " ns)))))

(defn describe-refusal
  "The sentences that explain a repair refused because it would swallow lines the change did not
   touch (a :failed result with :why :swallows-untouched), or nil."
  [{:keys [why swallowed proposed]}]
  (when (= :swallows-untouched why)
    (let [{:keys [lines form]} swallowed
          [they them are belong] (if (next lines) ["they" "them" "are" "belong"] ["it" "it" "is" "belongs"])]
      (str "Not repaired automatically: the indentation calls for " (str/replace proposed #"\badded\b|\bremoved\b" {"added" "add" "removed" "remove"})
           ", but that would put " (line-list lines) ", which this change did not touch, inside `" (:text form)
           "` (line " (:line form) "), a form the change wrote complete. If " (line-list lines) " " are
           " left over from before, delete " them "; if " they " " belong " inside that form, make that change yourself."))))

(defn repair
  "Tries to repair `text` when it has a delimiter error.

   Returns one of
     {:status :ok}                                        text already reads; nothing done
     {:status :repaired :text fixed
      :changes [{:line 12 :added \")\"} {:line 20 :removed \"]\" :added \")\"}]
      :summary \"line 12: added `)`; line 20: removed `]`, added `)`\"
      :blocks [{:line n} ..]}                              top-level blocks that were re-inferred
     {:status :failed :error <check result> :why keyword}  not repairable deterministically
       (with :why :swallows-untouched also :swallowed and :proposed, see `describe-refusal`)

   A repair is accepted only if the original has a delimiter error, every block that does
   not read can be re-inferred from its indentation by rewriting closing delimiters at line
   ends only, no block needs changes on more than `max-lines-per-block` lines (default 2:
   one miscounted run of closers, or one closer in the wrong place), and the result reads.
   Disagreement between indentation and delimiters in many places means something else is
   wrong - a broken string or character literal, pasted text, stale indentation - and
   balancing would only hide it.

   With `before`, the text before the change (when it reads), a repair is also refused when it
   would put lines the change did not touch inside a form the change wrote complete (see
   `swallowed`)."
  ([text] (repair text nil))
  ([text filename] (repair text filename nil))
  ([text filename {:keys [max-lines-per-block before] :or {max-lines-per-block 2}}]
   (let [err (check text filename)
         fail (fn [why] {:status :failed :error err :why why})]
     (cond
       (nil? err) {:status :ok}
       (= :string (:kind err)) (fail :unterminated-string)
       (not= :delimiter (:kind err)) (fail :not-a-delimiter-error)
       (:hint err) (fail :foreign-literal)
       :else
       (let [bs (analysed-blocks text filename)
             broken (remove :reads? bs)
             fixed (apply str (map #(if (:reads? %) (:text %) (get-in % [:inferred :text])) bs))]
         (cond
           (empty? broken) (fail :no-broken-block)
           (some #(:error (:inferred %)) broken) (fail (:error (:inferred (first (filter #(:error (:inferred %)) broken)))))
           (some #(> (count (:changes (:inferred %))) max-lines-per-block) broken) (fail :too-many-lines)
           (= fixed text) (fail :no-change)
           (some? (check fixed filename)) (fail :still-unreadable)
           :else
           (let [changes (vec (for [b broken, c (:changes (:inferred b))]
                                (update c :line + (:line b) 1)))
                 summary (str/join "; " (map describe-change changes))
                 in-scope (set (for [b broken
                                     k (range (:line b) (+ (:line b) (count (str/split (:text b) #"\n" -1))))]
                                 k))
                 swallow (when (and (string? before) (nil? (check before filename)))
                           (swallowed before text fixed in-scope))]
             (if swallow
               (assoc (fail :swallows-untouched) :swallowed swallow :proposed summary)
               {:status :repaired
                :text fixed
                :blocks (mapv #(hash-map :line (inc (:line %))) broken)
                :changes changes
                :summary summary}))))))))

;; ---------------------------------------------------------------------------------------
;; Indentation mismatches in text that reads.

(defn- mismatch
  "Describes the first disagreement in a block. `lines` are the block's lines, `base` its
   0-based first line."
  [lines base {:keys [line trail-line closed reopened]}]
  (when line
    (let [n (fn [l] (+ base l 1))
          src (fn [l] (clip (nth lines l "") 60))
          form (fn [o] (str "`" (clip (subs (nth lines (:line o) "") (min (:col o) (count (nth lines (:line o) "")))) 40) "`"
                            " (line " (n (:line o)) ")"))]
      (cond
        (seq reopened)
        {:line (n line)
         :key [:inside (src line)]
         :text (str "line " (n line) " `" (src line) "` is indented as part of " (form (first reopened))
                    ", but the delimiters end that form on line " (n trail-line) ".")}
        (seq closed)
        {:line (n line)
         :key [:after (src line)]
         :text (str "line " (n line) " `" (src line) "` is indented as if " (form (peek closed))
                    " had ended before it, but by the delimiters it is still inside that form.")}))))

(defn indentation-mismatches
  "For text that reads: places where the indentation implies a different nesting than the
   delimiters. In freshly written code this usually means a form ended up inside or outside
   the wrong parent - the kind of mistake that still compiles. One entry per top-level block:
   [{:line n :range \"line n\" :key stable-identity :text description}]."
  ([text] (indentation-mismatches text nil))
  ([text filename]
   (when (nil? (check text filename))
     (vec (for [b (infer/blocks text)
                :let [r (infer/infer (:text b))]
                :when (and (not (:error r)) (:changed? r))
                :let [m (mismatch (str/split-lines (:text b)) (:line b) (first (:reasons r)))]
                :when m]
            (assoc m :range (str "line " (:line m))))))))
