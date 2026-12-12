(ns formwork.check-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.check :as check]))

(deftest change-test
  (testing "a clean change says nothing"
    (is (= {:text "(ns a)\n(defn f [x] (inc x))\n" :status :ok :findings [] :mismatches [] :note nil}
           (check/change {:path "src/a.clj" :new-text "(ns a)\n(defn f [x] (inc x))\n"}))))
  (testing "non-Clojure files are passed through"
    (is (= :skipped (:status (check/change {:path "README.md" :new-text "((("})))))
  (testing "repairable delimiter errors are repaired and explained"
    (let [r (check/change {:path "src/a.clj" :new-text "(ns a)\n(defn f [x]\n  (let [y 1]\n    (+ x y))\n"})]
      (is (= :repaired (:status r)))
      (is (= "(ns a)\n(defn f [x]\n  (let [y 1]\n    (+ x y)))\n" (:text r)))
      (is (str/includes? (:note r) "line 4: added `)`"))
      (is (str/includes? (:note r) "4|     (+ x y)))"))))
  (testing "unrepairable syntax errors are reported with their position"
    (let [r (check/change {:path "src/a.clj" :new-text "(ns a)\n(def x 1.0/3)\n"})]
      (is (= :unreadable (:status r)))
      (is (str/includes? (:note r) "does not read as Clojure"))
      (is (str/includes? (:note r) "1.0/3"))))
  (testing "only diagnostics introduced by the change are reported"
    (let [old "(ns a)\n(defn f [x unused] (inc x))\n"
          r (check/change {:path "src/a.clj" :old-text old
                           :new-text (str old "(defn g [] (str/join \",\" [1 2]))\n")})]
      (is (= 1 (count (:findings r))))
      (is (str/includes? (:note r) "Unresolved namespace str"))
      (is (not (str/includes? (:note r) "unused binding")))))
  (testing "edn files are syntax-checked but not linted"
    (is (= :ok (:status (check/change {:path "config.edn" :new-text "{:a 1}"}))))
    (is (= :repaired (:status (check/change {:path "config.edn" :new-text "{:a [1 2}\n"})))))
  (testing "nesting that disagrees with indentation is pointed out, but only when new"
    (let [odd "(ns a)\n\n(defn g [x]\n  (cond\n    (pos? x) 1)\n    :else 2)\n"
          r (check/change {:path "src/a.clj" :new-text odd})]
      (is (= :ok (:status r)))
      (is (str/includes? (:note r) "Check the nesting"))
      (is (str/includes? (:note r) "line 6 `:else 2)` is indented as part of `(cond` (line 4)"))
      (is (not (str/includes? (str (:note (check/change {:path "src/a.clj" :old-text odd :new-text (str odd "(def z 1)\n")})))
                              "Check the nesting"))))))
