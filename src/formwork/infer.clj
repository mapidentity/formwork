(ns formwork.infer
  "Infers closing delimiters from indentation — the sound core of parinfer's indent mode.

   The rule: when a line of code starts at column x, every form opened at column x or to the
   right of it has ended, and every form opened left of x is still open. Only the *trail* of
   a line — the run of closing delimiters at its end, including closers dangling on lines of
   their own — is ever rewritten to make that true. A closing delimiter in the middle of a
   line is never touched: if one of those does not match, the text cannot be repaired from
   indentation and `infer` says so.

   No dependencies; works on text that does not read."
  (:require [clojure.string :as str]))

;; ------------------------------------------------------------------ lexer

(def ^:private open->close {\( \) \[ \] \{ \}})
(def ^:private closer? #{\) \] \}})

(defn- ws-char? [c] (or (= c \space) (= c \tab) (= c \,) (= c \return) (= c \formfeed)))

(defn- atom-end
  "End offset of the atom starting at `i`."
  [^String s i]
  (let [n (count s)]
    (loop [j i]
      (if (< j n)
        (let [c (.charAt s j)]
          (if (or (ws-char? c) (= c \newline) (open->close c) (closer? c) (= c \") (= c \;) (= c \\))
            j
            (recur (inc j))))
        j))))

(defn- string-end
  "Offset just past the closing quote of the string whose opening quote is at `i`, or nil."
  [^String s i]
  (let [n (count s)]
    (loop [j (inc i)]
      (when (< j n)
        (let [c (.charAt s j)]
          (cond (= c \\) (recur (+ j 2))
                (= c \") (inc j)
                :else (recur (inc j))))))))

(defn- char-literal-end
  "End offset of the character literal whose backslash is at `i`: `\\(`, `\\a`, `\\newline`, `\\u00e9`."
  [^String s i]
  (let [n (count s)
        j (inc i)]
    (cond
      (>= j n) j
      (Character/isLetterOrDigit (.charAt s j))
      (loop [k (inc j)]
        (if (and (< k n) (Character/isLetterOrDigit (.charAt s k))) (recur (inc k)) k))
      (= \newline (.charAt s j)) j
      :else (inc j))))

(defn lex
  "Tokens of `text`: [{:t :open|:close|:ws|:nl|:comment|:string|:char|:atom
                       :s start :e end :line 0-based :col 0-based}], :ch on delimiters.
   An unterminated string becomes one :string token with :unterminated? true."
  [^String text]
  (let [n (count text)]
    (loop [i 0, line 0, bol 0, acc (transient [])]
      (if (>= i n)
        (persistent! acc)
        (let [c (.charAt text i)
              tok (fn [t e] {:t t :s i :e e :line line :col (- i bol)})]
          (cond
            (= c \newline) (recur (inc i) (inc line) (inc i) (conj! acc (tok :nl (inc i))))
            (ws-char? c) (let [e (loop [j (inc i)] (if (and (< j n) (ws-char? (.charAt text j))) (recur (inc j)) j))]
                           (recur e line bol (conj! acc (tok :ws e))))
            (or (= c \;) (and (= c \#) (= i bol) (< (inc i) n) (= \! (.charAt text (inc i)))))
            (let [e (let [k (.indexOf text "\n" (int i))] (if (neg? k) n k))]
              (recur e line bol (conj! acc (tok :comment e))))
            (= c \") (if-let [e (string-end text i)]
                       (let [e (min e n)
                             body (subs text i e)
                             nls (count (filter #(= \newline %) body))
                             bol' (if (pos? nls) (+ i (inc (.lastIndexOf body "\n"))) bol)]
                         (recur e (+ line nls) bol' (conj! acc (tok :string e))))
                       (recur n line bol (conj! acc (assoc (tok :string n) :unterminated? true))))
            (= c \\) (let [e (char-literal-end text i)]
                       (recur e line bol (conj! acc (tok :char e))))
            (open->close c) (recur (inc i) line bol (conj! acc (assoc (tok :open (inc i)) :ch c)))
            (closer? c) (recur (inc i) line bol (conj! acc (assoc (tok :close (inc i)) :ch c)))
            :else (let [e (max (inc i) (atom-end text i))]
                    (recur e line bol (conj! acc (tok :atom e))))))))))

;; ------------------------------------------------------------------ helpers

(defn- logical-lines
  "Token runs between newlines (a multi-line string stays inside one logical line)."
  [tokens]
  (loop [ts (seq tokens), cur [], acc []]
    (if ts
      (let [t (first ts)]
        (if (= :nl (:t t))
          (recur (next ts) [] (conj acc cur))
          (recur (next ts) (conj cur t) acc)))
      (if (seq cur) (conj acc cur) acc))))

(defn- lcs
  "Longest common subsequence of two short vectors, as index pairs [[i j] ...]."
  [a b]
  (let [n (count a) m (count b)
        table (reduce (fn [t [i j]]
                        (assoc t [i j]
                               (if (= (nth a i) (nth b j))
                                 (inc (get t [(inc i) (inc j)] 0))
                                 (max (get t [(inc i) j] 0) (get t [i (inc j)] 0)))))
                      {}
                      (for [i (range (dec n) -1 -1) j (range (dec m) -1 -1)] [i j]))]
    (loop [i 0 j 0 acc []]
      (cond
        (or (>= i n) (>= j m)) acc
        (= (nth a i) (nth b j)) (recur (inc i) (inc j) (conj acc [i j]))
        (>= (get table [(inc i) j] 0) (get table [i (inc j)] 0)) (recur (inc i) j acc)
        :else (recur i (inc j) acc)))))

(defn- trail-edits
  "Edits that turn the existing trail (closer tokens) into the `required` closer chars with
   as few changes as possible. `anchor` is where closers go when no existing closer precedes
   them. Returns [{:at offset :delete 0|1 :insert \"\"|\")\" :ch c}]."
  [existing required anchor]
  (let [pairs (lcs (mapv :ch existing) required)
        kept-i (set (map first pairs))
        j->i (into {} (map (fn [[i j]] [j i]) pairs))
        deletions (for [[i t] (map-indexed vector existing) :when (not (kept-i i))]
                    {:at (:s t) :delete 1 :insert "" :ch (:ch t)})
        insertions (loop [j 0, at anchor, acc []]
                     (if (< j (count required))
                       (if-let [i (j->i j)]
                         (recur (inc j) (:e (nth existing i)) acc)
                         (recur (inc j) at (conj acc {:at at :delete 0 :insert (str (nth required j)) :ch (nth required j)})))
                       acc))]
    (concat deletions insertions)))

(defn- apply-edits [^String text edits]
  (let [sb (StringBuilder. text)]
    ;; right to left; at one offset the deletion goes first, and of several insertions the
    ;; last one goes first so that they end up in order
    (doseq [{:keys [at delete insert]} (sort-by (juxt (comp - :at) (comp - :delete) (comp - :order))
                                                 (map-indexed (fn [i e] (assoc e :order i)) edits))]
      (if (pos? delete)
        (.delete sb (int at) (int (+ at delete)))
        (.insert sb (int at) ^String insert)))
    (str sb)))

(defn- line-of
  "0-based line of offset `at` in `text`."
  [^String text at]
  (loop [i 0 line 0]
    (let [k (.indexOf text "\n" (int i))]
      (if (or (neg? k) (>= k at)) line (recur (inc k) (inc line))))))

;; ------------------------------------------------------------------ inference

(defn infer
  "Re-derives the closing delimiters of `text` (a top-level block, or any text whose forms
   start at column 0) from its indentation.

   Returns {:text inferred
            :changed? boolean
            :changes [{:line 0-based :removed \"]\" :added \")\"}]   one entry per changed line
            :reasons [{:line  0-based line of code whose indentation decides
                       :trail-line  line whose trail changes because of it
                       :closed [opener ..]    forms that end before :line by indentation but
                                              were still open (opener = {:ch :line :col})
                       :reopened [opener ..]}]}  forms that the closers before :line end although,
                                              by indentation, :line still belongs to them
   or {:error kind :line 0-based :col 0-based} when indentation cannot decide:
     :midline-closer       a closer in the middle of a line does not match
     :form-ends-midline    the top-level form ends in the middle of a line, with code after it
     :indented-toplevel    an indented line is not inside any form
     :unterminated-string, :tabs"
  [^String text]
  (let [tokens (lex text)]
    (if-let [bad (first (filter :unterminated? tokens))]
      {:error :unterminated-string :line (:line bad) :col (:col bad)}
      (let [settle (fn [stack trail x]
                     ;; the forms opened at column >= x end in `trail`
                     (let [closing (vec (take-while #(>= (:col %) x) (rseq stack)))
                           n (count closing)
                           required (mapv #(open->close (:ch %)) closing)
                           edits (when trail (trail-edits (:closers trail) required (:anchor trail)))]
                       {:stack (subvec stack 0 (- (count stack) n))
                        :edits edits
                        :closing closing
                        :stuck? (and (nil? trail) (pos? n))}))
            reason (fn [s trail line]
                     (when (seq (:edits s))
                       (let [had (count (:closers trail))
                             need (count (:closing s))]
                         {:line line
                          :trail-line (line-of text (:at (first (:edits s))))
                          :closed (if (> need had) (subvec (:closing s) had) [])
                          ;; innermost first: the forms the extra closers of the trail ended
                          :reopened (vec (take (max 0 (- had need)) (rseq (:stack s))))})))
            result (fn [edits reasons]
                     (let [by-line (fn [pred]
                                     (reduce (fn [m e] (update m (line-of text (:at e)) str (:ch e)))
                                             (sorted-map) (filter pred edits)))
                           removed (by-line #(pos? (:delete %)))
                           added (by-line #(zero? (:delete %)))]
                       {:text (if (seq edits) (apply-edits text edits) text)
                        :changed? (boolean (seq edits))
                        :reasons reasons
                        :changes (vec (for [line (sort (distinct (concat (keys removed) (keys added))))]
                                        (cond-> {:line line}
                                          (removed line) (assoc :removed (removed line))
                                          (added line) (assoc :added (added line)))))}))]
        (loop [lines (seq (logical-lines tokens))
               stack []      ; open delimiters {:ch :col :line}, outermost first
               trail nil     ; closers after the last line of code: {:closers [tokens] :anchor offset}
               edits []
               reasons []]
          (if-not lines
            (let [{:keys [stuck?] :as s} (settle stack trail -1)]
              (if stuck?
                {:error :midline-closer :line 0 :col 0}
                (result (into edits (:edits s))
                        (if-let [r (reason s trail nil)] (conj reasons r) reasons))))
            (let [toks (first lines)
                  code (vec (remove #(#{:ws :comment} (:t %)) toks))
                  leading (vec (take-while #(= :close (:t %)) code))
                  body (subvec code (count leading))
                  trail (cond
                          (empty? leading) trail
                          trail (update trail :closers into leading)
                          :else {:closers leading :anchor (:s (first leading))})]
              (cond
                ;; blank, comment-only or closers-only line: no indentation point
                (empty? body) (recur (next lines) stack trail edits reasons)

                (let [t (first code)] (str/includes? (subs text (- (:s t) (:col t)) (:s t)) "\t"))
                {:error :tabs :line (:line (first code)) :col 0}

                :else
                (let [x (:col (first body))
                      {:keys [stuck?] :as s} (settle stack trail x)
                      n-trailing (count (take-while #(= :close (:t %)) (rseq body)))
                      mid (subvec body 0 (- (count body) n-trailing))
                      last-mid (peek mid)
                      walked (reduce (fn [st t]
                                       (case (:t t)
                                         :open (conj st {:ch (:ch t) :col (:col t) :line (:line t)})
                                         :close (cond
                                                  (not (and (seq st) (= (:ch t) (open->close (:ch (peek st))))))
                                                  (reduced {:error :midline-closer :line (:line t) :col (:col t)})
                                                  ;; the top-level form ends here, yet code follows
                                                  (and (= 1 (count st)) (not (identical? t last-mid)))
                                                  (reduced {:error :form-ends-midline :line (:line t) :col (:col t)})
                                                  :else (pop st))
                                         st))
                                     (:stack s) mid)]
                  (cond
                    stuck? {:error :midline-closer :line (:line (first body)) :col x}
                    (and (pos? x) (empty? (:stack s)) (some? trail))
                    {:error :indented-toplevel :line (:line (first body)) :col x}
                    (map? walked) walked
                    :else (recur (next lines) walked
                                 {:closers (subvec body (- (count body) n-trailing)) :anchor (:e last-mid)}
                                 (into edits (:edits s))
                                 (if-let [r (reason s trail (:line (first body)))] (conj reasons r) reasons))))))))))))

;; ------------------------------------------------------------------ blocks

(defn blocks
  "Splits `text` into top-level blocks: a block starts at each line of code that begins at
   column 0 with something other than a closing delimiter (and is not inside a string).
   Returns [{:text s :line 0-based first line}], which concatenate to `text`."
  [^String text]
  (let [starts (->> (logical-lines (lex text))
                    (keep (fn [toks]
                            (let [t (first (remove #(= :ws (:t %)) toks))]
                              (when (and t (zero? (:col t)) (not (#{:close :comment} (:t t))))
                                [(:s t) (:line t)]))))
                    vec)
        starts (if (or (empty? starts) (pos? (ffirst starts))) (into [[0 0]] starts) starts)
        ends (conj (mapv first (rest starts)) (count text))]
    (mapv (fn [[s line] e] {:text (subs text s e) :line line}) starts ends)))
