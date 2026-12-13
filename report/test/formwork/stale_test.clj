(ns formwork.stale-test
  "What a successful load does not establish, as a fixture: a cross-file rename (found in a
   real agent run; the five levels are in docs/loop-design.md §4). Every load the agent caused succeeds and is
   reported loaded; the running process still has the old definition, a file nobody edited
   keeps working through it, and a fresh process cannot load that file. The library reports
   the loads; it does not remove the old var, and the test checks that it does not."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.report :as report]))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "formwork-stale-" (into-array java.nio.file.attribute.FileAttribute []))))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f) (run! delete-tree (.listFiles f)))
  (.delete f))

(defn- events [dir]
  (->> (.listFiles (io/file dir "loop"))
       (filter #(str/ends-with? (.getName ^java.io.File %) ".events"))
       (mapcat #(str/split-lines (slurp %)))
       (map edn/read-string)))

(defn- bb-on-path? []
  (try (zero? (:exit (sh/sh "bb" "--version"))) (catch Exception _ false)))

(deftest a-rename-loads-and-leaves-the-old-definition
  (let [dir (temp-dir)
        ;; namespaces of their own for each run: the old var must not come from an earlier one
        n (str "stale" (System/nanoTime))
        src (io/file dir "src")
        file (fn [x] (io/file src n (str x ".clj")))
        put! (fn [x text] (io/make-parents (file x)) (spit (file x) text) (str (file x)))
        a (fn [def-name] (str "(ns " n ".a)\n(defn " def-name " [s] (str \"<\" s \">\"))\n"))
        b (fn [use-name] (str "(ns " n ".b (:require [" n ".a :as a]))\n(defn title [s] (a/" use-name " s))\n"))
        c (str "(ns " n ".c (:require [" n ".a :as a]))\n(defn badge [s] (a/wrap s))\n")
        call (fn [sym & args] (apply (deref (resolve (symbol (str n "." sym)))) args))]
    (with-redefs-fn {#'formwork.report/base-dir (fn [] dir)}
      (fn []
        (reset! @#'formwork.report/runtime nil)
        (try
          (report/watching! {:loader "test" :paths ["src"]})
          (testing "before: a, b and c load; c uses a/wrap"
            (doseq [[x text] [["a" (a "wrap")] ["b" (b "wrap")] ["c" c]]]
              (let [p (put! x text)] (report/load! p #(load-file p))))
            (is (= "<x>" (call "c/badge" "x"))))

          (testing "the agent renames a/wrap to a/enclose and updates b, not c: both loads succeed"
            (let [pa (put! "a" (a "enclose"))
                  pb (put! "b" (b "enclose"))]
              (report/load! pa #(load-file pa))
              (report/load! pb #(load-file pb))
              (is (= [:loaded :loaded :loaded :loaded :loaded]
                     (map :status (filter #(= :load/finished (:type %)) (events dir))))
                  "every load is reported loaded; nothing fails")
              (is (= "<x>" (call "b/title" "x")) "b uses the new name")))

          (testing "loaded (level 2) says nothing of what else the process holds (level 3): the old definition is still there"
            (is (some? (resolve (symbol (str n ".a/wrap")))) "a/wrap was not removed (by load-file, nor by the library)")
            (is (= "<x>" (call "c/badge" "x")) "c, never reloaded, works through the old var"))

          (testing "loaded in this process (level 2) is not loadable in a fresh one (level 4): a fresh process cannot load c"
            (if (bb-on-path?)
              (let [r (sh/sh "bb" "-cp" (str src) "-e" (str "(require '" n ".c)"))]
                (is (not (zero? (:exit r))))
                (is (re-find #"wrap" (str (:err r) (:out r))) "the reason names the removed var"))
              (println "stale-test: bb not on the PATH; the fresh-process check was skipped")))

          (finally
            (reset! @#'formwork.report/runtime nil)
            (remove-ns (symbol (str n ".c")))
            (remove-ns (symbol (str n ".b")))
            (remove-ns (symbol (str n ".a")))
            (delete-tree dir)))))))
