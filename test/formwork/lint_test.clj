(ns formwork.lint-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.kondo :as kondo]
            [formwork.lint :as lint]))

(def sample
  "(ns x (:require [clojure.string :as str] [clojure.set :as set]))
(defn f [a b] (str/upper a))
(defn g [xs] (f 1) (map inc xs) (let [q 1] (undefined-fn 2)))
")

(deftest levels-test
  (let [fs (lint/actionable (lint/lint-text sample "src/x.clj"))
        by-type (group-by (comp keyword :type) fs)]
    (testing "levels are clj-kondo's own: without project configuration, its defaults"
      (is (= :error (lint/level (first (:invalid-arity by-type)))))
      (is (= :error (lint/level (first (:unresolved-symbol by-type)))))
      (is (= :warning (lint/level (first (:unresolved-var by-type)))))
      (is (= :warning (lint/level (first (:unused-value by-type)))))
      (is (= :warning (lint/level (first (:unused-binding by-type))))))
    (testing "broken sorts first"
      (is (= [:broken :suspicious] (dedupe (map :tier fs)))))))

(deftest report-test
  (let [text "(ns x)\n\n(defn f [a]\n  (do (inc a)))\n\n(defn g [] (undefined-thing))\n"
        found (lint/lint-text text "src/x.clj")
        types #(set (map (comp keyword :type) %))]
    (testing "default: what the research measured — broken and suspicious, no style"
      (is (= #{:unresolved-symbol} (types (lint/actionable found))))
      (is (contains? (types found) :redundant-do) "clj-kondo does report the style finding"))
    (testing "by level: everything the levels mark as a warning, style included"
      (is (= #{:unresolved-symbol :redundant-do} (types (lint/actionable found {:report #{:error :warning}})))))
    (testing "labels: error for what will not run, else the level"
      (is (= ["error" "warning"] (map lint/label (lint/actionable found {:report #{:error :warning}})))))))

(deftest project-configuration-test
  (fs/with-temp-dir [root {}]
    (fs/create-dirs (fs/path root ".clj-kondo"))
    (spit (str (fs/path root ".clj-kondo" "config.edn"))
          "{:linters {:unresolved-var {:level :error} :unused-binding {:level :off}}}")
    (let [fs (lint/lint-text sample "src/x.clj" {:root (str root)})
          by-type (group-by (comp keyword :type) fs)]
      (is (= :error (lint/level (first (:unresolved-var by-type)))) "the project raised a level")
      (is (empty? (:unused-binding by-type)) "the project switched a linter off")
      (is (= :warning (lint/level (first (:unused-value by-type)))) "everything else: clj-kondo's defaults"))))

(deftest new-findings-test
  (let [before (lint/lint-text sample "src/x.clj")
        after (lint/lint-text (str "\n\n" sample "(defn h [] (nope))\n") "src/x.clj")
        fresh (lint/new-findings before after)]
    (is (= ["Unresolved symbol: nope"] (map :message fresh))
        "shifting code by two lines does not re-report old findings")
    (is (empty? (lint/new-findings before before)))))

(deftest format-test
  (let [text (lint/format-findings (lint/actionable (lint/lint-text sample "src/x.clj")) {:limit 3})]
    (is (str/includes? text "error: x/f is called with 1 arg but expects 2"))
    (is (str/includes? text "… and "))))

(deftest cross-namespace-test
  (fs/with-temp-dir [root {}]
    (fs/create-dirs (fs/path root "src" "app"))
    (spit (str (fs/path root "src" "app" "util.clj")) "(ns app.util)\n(defn double-it [x] (* 2 x))\n")
    (lint/analyze! (str root) [(str (fs/path root "src" "app" "util.clj"))])
    (let [text "(ns app.core (:require [app.util :as u]))\n(defn run [] (u/triple-it 1) (u/double-it 1 2))\n"
          msgs (map :message (lint/actionable (lint/lint-text text "src/app/core.clj" (str root))))]
      (is (some #(str/includes? % "Unresolved var: u/triple-it") msgs) "hallucinated project function")
      (is (some #(str/includes? % "app.util/double-it is called with 2 args but expects 1") msgs)))))

(deftest a-locked-cache-is-waited-for
  ;; a stand-in for clj-kondo that finds its cache locked twice, then answers
  (let [dir (fs/create-temp-dir {:prefix "formwork-lock-"})
        exe (str (fs/path dir "clj-kondo"))
        stand-in! (fn [message]
                    (fs/delete-if-exists (fs/path dir "runs"))
                    (spit exe (str "#!/bin/sh\necho x >> '" dir "/runs'\n"
                                   "if [ $(wc -l < '" dir "/runs') -lt 3 ]; then echo '" message "' >&2; exit 1; fi\n"
                                   "echo '{\"findings\":[{\"type\":\"syntax\",\"message\":\"m\"}]}'; exit 3\n"))
                    (fs/set-posix-file-permissions exe "rwxr-xr-x"))
        lint #(with-redefs [kondo/executable (constantly exe)] (lint/lint-text "(ns a)" "src/a.clj"))]
    (try
      (stand-in! "java.lang.Exception: Clj-kondo cache is locked by other thread or process.")
      (is (= ["m"] (map :message (lint))))
      (testing "any other failure is one, at once"
        (stand-in! "out of memory")
        (is (thrown-with-msg? Exception #"clj-kondo failed" (lint)))
        (is (= 1 (count (fs/read-all-lines (fs/path dir "runs"))))))
      (finally (fs/delete-tree dir)))))
