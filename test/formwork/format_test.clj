(ns formwork.format-test
  (:require [clojure.test :refer [deftest is testing]]
            [formwork.format :as fmt]))

(def ^:private cljfmt?
  "The runner stops before the tests when the library is missing (`bb test:setup`); this guard
   is for running the namespace on its own."
  (= :ok (#'fmt/load-engine! :cljfmt)))

(deftest changed-forms-only
  (if-not cljfmt?
    (println "skipped: cljfmt not installed (bb test:setup)")
    (let [text "(ns a)\n\n(defn f [x]\n(inc x))\n\n(defn g [y]\n(dec y))\n"]
      (testing "only the forms that differ from the baseline are formatted"
        (let [r (fmt/format-text text {:formatter :cljfmt :baseline "(ns a)\n\n(defn f [x]\n(inc x))\n\n(defn g [y] y)\n"})]
          (is (= [6] (map :line (:formatted r))))
          (is (= "(ns a)\n\n(defn f [x]\n(inc x))\n\n(defn g [y]\n  (dec y))\n" (:text r)))))
      (testing "a baseline that does not read (the session started with the file broken)"
        (let [r (fmt/format-text text {:formatter :cljfmt :baseline "(ns a)\n\n(defn f [x]\n(inc x))\n\n(defn g [y]\n(dec y)\n"})]
          (is (= [6] (map :line (:formatted r))) "the unchanged forms are still left alone")))
      (testing "no baseline: every form"
        (is (= [3 6] (map :line (:formatted (fmt/format-text text {:formatter :cljfmt :baseline nil})))))))))
