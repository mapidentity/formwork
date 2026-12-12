(ns formwork.forms
  "Top-level forms as the unit of reading and editing.

   A Clojure file is a sequence of top-level forms, nearly all of which define one named
   thing. Addressing code by that name instead of by exact text or line number gives an agent
   an edit that cannot damage anything outside the form it names, needs no `old text`, and
   whose new code can be validated on its own before the file is touched.

     index          forms of a file with kind, name, line range, arglists, first doc line
     outline        the index rendered for an agent (≈ one line per form)
     replace-form   swap one named form for new code
     insert-form    add new top-level code before/after a named form or at the end"
  (:require [clojure.string :as str]
            [formwork.repair :as repair]
            [rewrite-clj.zip :as z]))

;; ------------------------------------------------------------------ index

(defn- line-offsets
  "Vector of the character offset at which each (1-based) line starts."
  [^String text]
  (loop [i 0, acc [0]]
    (let [j (.indexOf text "\n" (int i))]
      (if (neg? j) acc (recur (inc j) (conj acc (inc j)))))))

(defn- offset [offsets [row col]]
  (+ (nth offsets (dec row)) (dec col)))

(defn- unwrap-meta
  "For `^:private foo` returns the zipper at `foo`."
  [zloc]
  (if (and zloc (= :meta (z/tag zloc)))
    (recur (-> zloc z/down z/rightmost))
    zloc))

(defn- squash [s]
  (str/replace (str/trim (str s)) #"\s+" " "))

(defn- first-doc-line [s]
  (let [line (-> s (str/replace #"^\"|\"$" "") (str/replace "\\\"" "\"") str/split-lines first str/trim)]
    (when (seq line) (if (> (count line) 80) (str (subs line 0 77) "…") line))))

(defn- def-details
  "For a def-like list form: name, dispatch value (defmethod), arglists, doc."
  [zloc]
  (let [head (z/down zloc)
        kind (z/string head)
        name-loc (some-> head z/right unwrap-meta)
        named? (and name-loc (#{:token} (z/tag name-loc))
                    (not (re-find #"^[\"\d:\\]" (z/string name-loc))))
        rest-locs (when name-loc
                    (->> (iterate z/right (z/right (if (= :meta (z/tag (z/right head))) (z/right head) name-loc)))
                         (take-while some?)))
        dispatch (when (and named? (= "defmethod" kind)) (some-> (first rest-locs) z/string squash))
        rest-locs (if dispatch (rest rest-locs) rest-locs)
        doc (some->> rest-locs (take 2) (filter #(and (#{:token :multi-line} (z/tag %)) (str/starts-with? (z/string %) "\"")))
                     first z/string first-doc-line)
        arglists (when (re-find #"^(defn-?|defmacro|defmethod|fn)$" kind)
                   (let [vecs (filter #(= :vector (z/tag %)) rest-locs)
                         lists (filter #(and (= :list (z/tag %)) (some-> % z/down z/tag (= :vector))) rest-locs)]
                     (cond (seq vecs) [(squash (z/string (first vecs)))]
                           (seq lists) (mapv #(squash (z/string (z/down %))) lists))))]
    (cond-> {:kind kind}
      named? (assoc :name (z/string name-loc))
      dispatch (assoc :dispatch dispatch)
      (seq arglists) (assoc :arglists arglists)
      doc (assoc :doc doc)
      (and named? (or (= "defn-" kind)
                      (some-> head z/right z/string (str/includes? "^:private"))))
      (assoc :private? true))))

(defn index
  "Top-level forms of `text` (which must read), in file order:
     {:kind \"defn\" :name \"f\" :id \"f\" :start-line 3 :end-line 9 :start 41 :end 220
      :arglists [\"[x]\"] :doc \"…\" :private? true}
   :id is the name, or `name dispatch-value` for defmethod; forms without a name (comment,
   reader conditionals, bare expressions) have :id nil."
  [text]
  (let [offsets (line-offsets text)]
    (loop [zloc (z/of-string text {:track-position? true}), acc []]
      (if (or (nil? zloc) (z/end? zloc))
        acc
        (let [[start end] (z/position-span zloc)
              inner (unwrap-meta zloc)
              details (case (z/tag inner)
                        :list (def-details inner)
                        :reader-macro {:kind "reader-conditional"}
                        {:kind (name (z/tag inner))})
              id (when (:name details)
                   (if (:dispatch details) (str (:name details) " " (:dispatch details)) (:name details)))]
          (recur (z/right zloc)
                 (conj acc (cond-> (assoc details
                                          :start-line (first start)
                                          :end-line (if (= 1 (second end)) (dec (first end)) (first end))
                                          :start (offset offsets start)
                                          :end (offset offsets end))
                             id (assoc :id id)))))))))

(defn- describe-form [{:keys [kind id start-line end-line]}]
  (str kind (when id (str " " id)) " (lines " start-line "–" end-line ")"))

(defn find-form
  "Finds the form addressed by `id`: a name (`place-order`), a defmethod with its dispatch
   value (`area :circle`), optionally prefixed by its kind (`defmethod area :circle`).
   Returns {:form f} or {:error message}."
  [idx id]
  (let [want (squash id)
        matches (filter (fn [f]
                          (and (:id f)
                               (or (= want (:id f))
                                   (= want (str (:kind f) " " (:id f))))))
                        idx)
        ;; `(declare f)` followed by `(defn f …)`: the definition is what is meant
        matches (if (> (count matches) 1) (or (seq (remove #(= "declare" (:kind %)) matches)) matches) matches)]
    (cond
      (= 1 (count matches)) {:form (first matches)}
      (seq matches) {:error (str "`" id "` is ambiguous: " (str/join "; " (map describe-form matches))
                                 ". Add the kind or dispatch value, e.g. `defmethod " (:id (first matches)) "`.")}
      :else
      (let [by-name (filter #(= want (:name %)) idx)
            close (->> idx (keep :id) (filter #(or (str/includes? % want) (str/includes? want %))) (take 5))]
        {:error (str "No top-level form named `" id "`."
                     (cond (seq by-name) (str " There is: " (str/join "; " (map describe-form by-name)) ".")
                           (seq close) (str " Similar: " (str/join ", " close) ".")
                           :else (str " Forms in this file: "
                                      (str/join ", " (take 30 (keep :id idx))) ".")))}))))

;; ------------------------------------------------------------------ outline

(defn outline
  "Renders the structure of a file: one line per top-level form."
  [text & [{:keys [path]}]]
  (if-let [err (repair/check text path)]
    (str (when path (str path ": ")) "cannot be outlined — " (repair/describe err))
    (let [idx (index text)
          ns-form (first (filter #(= "ns" (:kind %)) idx))
          total (count (str/split-lines text))
          width (count (str total))
          fmt-range (fn [{:keys [start-line end-line]}]
                      (format (str "%" width "d-%-" width "d") start-line end-line))]
      (str/join
       "\n"
       (concat
        [(str (when path (str path "  ")) (when ns-form (str "(ns " (:name ns-form) ")  ")) total " lines")]
        (for [f idx :when (not= "ns" (:kind f))]
          (str "  " (fmt-range f) "  " (:kind f)
               (when (:id f) (str " " (:id f)))
               (when (:arglists f) (str " " (str/join " " (:arglists f))))
               (when (:doc f) (str "  ; " (:doc f))))))))))

;; ------------------------------------------------------------------ edits

(defn- prepare-code
  "New code must read on its own. Delimiter errors are repaired when that is unambiguous.
   Returns {:code c :repaired? bool} or {:error message}."
  [code path]
  (let [code (str/trim (str code))
        r (repair/repair code path)]
    (case (:status r)
      :ok {:code code}
      :repaired {:code (str/trim (:text r)) :repaired? true :repair-summary (:summary r)}
      :failed {:error (str "The new code does not read as Clojure — " (repair/describe (:error r))
                           ". Nothing was changed.")})))

(defn replace-form
  "Replaces the top-level form `id` in `text` with `code` (one or more complete forms).
   Returns {:text new-text :form old-form :repaired? bool} or {:error message}."
  [text id code & [{:keys [path]}]]
  (if-let [err (repair/check text path)]
    {:error (str "The file does not read as Clojure, so its forms cannot be addressed — "
                 (repair/describe err) ". Fix that first (edit or write).")}
    (let [{:keys [form error]} (find-form (index text) id)]
      (if error
        {:error error}
        (let [{:keys [code repaired? repair-summary] :as prepared} (prepare-code code path)]
          (if (:error prepared)
            prepared
            {:text (str (subs text 0 (:start form)) code (subs text (:end form)))
             :form form
             :repaired? (boolean repaired?)
             :repair-summary repair-summary}))))))

(defn insert-form
  "Inserts `code` as new top-level form(s): before or after the form `anchor`, or at the end
   of the file when no anchor is given. Returns {:text … :line n} or {:error …}."
  [text code & [{:keys [before after path]}]]
  (if-let [err (repair/check text path)]
    {:error (str "The file does not read as Clojure, so its forms cannot be addressed — "
                 (repair/describe err) ". Fix that first (edit or write).")}
    (let [{:keys [code repaired? repair-summary] :as prepared} (prepare-code code path)
          anchor (or before after)
          found (when anchor (find-form (index text) anchor))
          fixed {:repaired? (boolean repaired?) :repair-summary repair-summary}]
      (cond
        (:error prepared) prepared
        (:error found) found
        before (let [at (:start (:form found))]
                 (merge fixed {:text (str (subs text 0 at) code "\n\n" (subs text at))
                               :line (:start-line (:form found))}))
        after (let [at (:end (:form found))]
                (merge fixed {:text (str (subs text 0 at) "\n\n" code (subs text at))
                              :line (+ 2 (:end-line (:form found)))}))
        :else (let [base (str/trimr text)]
                (merge fixed {:text (str base (when (seq base) "\n\n") code "\n")
                              :line (+ 2 (count (str/split-lines base)))}))))))
