(ns formwork.format
  "Formatting with the project's formatter, conservatively.

   Which formatter: the :format/formatter setting (formwork.config) — explicit configuration,
   else what the project's tooling shows (its formatting command, then its formatter files),
   else cljfmt with its standard defaults. Its rules come from the project's own file
   (.cljfmt.edn and the other names cljfmt reads, project.clj :cljfmt, .zprintrc,
   .zprint.edn); formwork adds none.

   How: the formatter runs inside formwork's Babashka process as a library (cljfmt or zprint,
   fetched from Clojars by Babashka on first use, no Java). Only top-level forms that changed
   are formatted — forms whose text does not occur in the baseline (the file as it was before
   the agent's changes); everything else keeps its bytes. A formatted form is kept only when
   it differs from the original in layout alone (same tokens and comments in the same order);
   otherwise it is left as it was and reported. Delimiter repair is separate and runs first: a file that does not read
   is never formatted.

   When: on request (`formwork format`). Automatic formatting (:format/auto) is off by
   default: whether it helps an agent has not been measured, and text that changes under
   the agent makes its next exact-text edit fail (docs/DESIGN.md)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as parser]))

(def libraries
  {:cljfmt '{dev.weavejester/cljfmt {:mvn/version "0.13.1"}}
   :zprint '{zprint/zprint {:mvn/version "1.3.0"}}})

(def ^:private loaded (atom {}))

(defn installed?
  "Is the formatter library in the local Maven repository? Formwork downloads it only in
   `formwork setup`; everything else uses what is there."
  [formatter]
  (let [[lib {v :mvn/version}] (first (get libraries formatter))
        group (str/replace (or (namespace lib) (name lib)) "." "/")]
    (fs/exists? (fs/path (System/getProperty "user.home") ".m2" "repository" group (name lib) v
                         (str (name lib) "-" v ".jar")))))

(defn- load-engine!
  "Loads the formatter library into this process. Returns :ok or an error message. Fetches it
   from Clojars only when `fetch?` (formwork setup)."
  [formatter & [fetch?]]
  (or (get @loaded formatter)
      (let [r (try
                (when-not (or fetch? (installed? formatter))
                  (throw (ex-info (str "The " (name formatter) " library is not installed: run `formwork setup` "
                                       "to fetch it (" (str/join " " (map (fn [[l {v :mvn/version}]] (str l " " v))
                                                                          (get libraries formatter)))
                                       ", from Clojars)") {::missing true})))
                ((requiring-resolve 'babashka.deps/add-deps) {:deps (get libraries formatter)})
                (case formatter
                  :cljfmt (require 'cljfmt.core 'cljfmt.config)
                  :zprint (require 'zprint.core))
                :ok
                (catch Throwable t
                  (if (::missing (ex-data t))
                    (str (ex-message t) ".")
                    (str "The " (name formatter) " library could not be loaded (" (ex-message t) ")."))))]
        (swap! loaded assoc formatter r)
        r)))

(defn install!
  "Fetches the formatter library (formwork setup). Returns :ok or an error message."
  [formatter]
  (swap! loaded dissoc formatter)
  (load-engine! formatter true))

(defn available?
  "Can `formatter` be used? {:ok true} or {:error message}."
  [formatter]
  (case formatter
    (:cljfmt :zprint) (let [r (load-engine! formatter)] (if (= :ok r) {:ok true} {:error r}))
    :none {:error "Formatting is switched off (:format/formatter :none)."}
    {:error (str "Unknown formatter " formatter ".")}))

;; ------------------------------------------------------------------ the formatters

(defn- cljfmt-options
  "The project's cljfmt configuration as cljfmt itself reads it (from the module root up).
   cljfmt reads a .cljfmt.clj with the Clojure reader; with *read-eval* off, `#=(…)` in such a
   file is refused instead of run inside formwork."
  [root]
  (binding [*read-eval* false]
    ((resolve 'cljfmt.config/load-config) (str root))))

(defn- zprint-options
  "The project's zprint options: the file found by discovery, read as data."
  [config-file]
  (if (and config-file (fs/regular-file? config-file))
    (edn/read-string (slurp (str config-file)))
    {}))

(defn- formatter-fn
  "A function from form text to formatted form text for the project."
  [formatter {:keys [root formatter-config]}]
  (case formatter
    :cljfmt (let [opts (cljfmt-options root)
                  reformat (resolve 'cljfmt.core/reformat-string)]
              (fn [text] (reformat text opts)))
    :zprint (let [opts (zprint-options formatter-config)
                  zprint-file-str (resolve 'zprint.core/zprint-file-str)]
              (fn [text] (str/trimr (zprint-file-str text "formwork" opts))))))

;; ------------------------------------------------------------------ safety

(defn- tokens
  "The form as structure and atoms in order — node kinds, every token, every comment —
   without whitespace, newlines and commas. Two texts with the same tokens differ only in
   layout, so they mean the same, evaluate in the same order and keep the same comments.
   (Stricter than comparing the data read: it also refuses reordered map keys.)"
  [text]
  (try
    (->> (tree-seq n/inner? n/children (parser/parse-string-all text))
         (remove #(#{:whitespace :newline :comma} (n/tag %)))
         (mapv #(if (n/inner? %) (n/tag %) [(n/tag %) (str/trim (n/string %))])))
    (catch Exception _ ::unreadable)))

(defn- layout-only? [a b]
  (let [ta (tokens a)]
    (and (not= ::unreadable ta) (= ta (tokens b)))))

;; ------------------------------------------------------------------ forms

(defn- top-level
  "The file as a vector of [kind text line column] pieces, kind :form for top-level forms."
  [text]
  (let [root (parser/parse-string-all text)]
    (loop [nodes (n/children root) line 1 col 1 acc []]
      (if-let [node (first nodes)]
        (let [s (n/string node)
              lines (str/split s #"\n" -1)
              next-line (+ line (dec (count lines)))
              next-col (if (> (count lines) 1) (inc (count (peek lines))) (+ col (count s)))
              kind (if (#{:whitespace :newline :comma :comment} (n/tag node)) :space :form)]
          (recur (rest nodes) next-line next-col (conj acc [kind s line col])))
        acc))))

(defn- unchanged-test
  "A test for 'this top-level form was there before': its text is one of the baseline's
   top-level forms; for a baseline that does not read (the session started while the file was
   broken), its text occurs in the baseline. nil without a baseline: every form is changed."
  [baseline]
  (when (string? baseline)
    (if-let [old (try (frequencies (keep (fn [[kind s]] (when (= :form kind) s)) (top-level baseline)))
                      (catch Exception _ nil))]
      #(pos? (get old % 0))
      #(str/includes? baseline %))))

(defn format-text
  "Formats the changed top-level forms of `text`. `baseline` is the text before the agent's
   changes (nil: every form counts as changed; :all as well). Returns
   {:text new-text :formatted [{:line l :end-line l2}] :skipped [{:line l :why w}]}."
  [text {:keys [formatter baseline] :as opts}]
  (let [fmt (formatter-fn formatter opts)
        unchanged? (unchanged-test baseline)
        pieces (top-level text)
        results (for [[kind s line col] pieces]
                  (cond
                    (not= :form kind) {:text s}
                    (and unchanged? (unchanged? s)) {:text s}   ; unchanged form
                    (not= 1 col) {:text s :skipped {:line line :why "does not start at the beginning of a line"}}
                    :else
                    (let [out (try (fmt s) (catch Throwable t (ex-info (ex-message t) {})))]
                      (cond
                        (instance? Throwable out) {:text s :skipped {:line line :why (str "formatter error: " (ex-message out))}}
                        (= out s) {:text s}
                        (not (layout-only? s out))
                        {:text s :skipped {:line line :why "the formatter would change more than layout"}}
                        :else {:text out :formatted {:line line :end-line (+ line (count (re-seq #"\n" s)))}}))))]
    {:text (apply str (map :text results))
     :formatted (vec (keep :formatted results))
     :skipped (vec (keep :skipped results))}))

(defn layout-fn
  "A function from Clojure text to `formatter`'s layout of it (nil when the formatter fails on
   that text), or nil when the formatter cannot be used here. It never downloads: a library that
   is not installed means nil. Used to tell a layout the project's formatter makes from a nesting
   mistake (formwork.check). `opts` as for `format-text`: :root, :formatter-config."
  [formatter opts]
  (when (and (#{:cljfmt :zprint} formatter) (= :ok (load-engine! formatter)))
    (let [f (formatter-fn formatter opts)]
      (fn [text] (try (f text) (catch Throwable _ nil))))))

(defn describe-formatter
  "A short name of the formatter and its configuration source for notes."
  [formatter {:keys [formatter-config]}]
  (str (name formatter)
       (if formatter-config
         (str " (" (fs/file-name formatter-config) ")")
         " (standard settings)")))
