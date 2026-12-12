(ns formwork.check-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.check :as check]
            [formwork.format :as fmt]))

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
                              "Check the nesting")))))
  (testing "a repair that would swallow lines the change did not touch is refused and explained"
    (let [old "(ns a)\n\n(defn total [order]\n  (let [price (reduce +\n                      (map :price (:items order)))]\n    price))\n"
          new "(ns a)\n\n(defn total [order]\n  (let [price (sum-prices order)]\n                      (map :price (:items order)))]\n    price))\n"
          r (check/change {:path "src/a.clj" :old-text old :new-text new :lint? false})]
      (is (= :unreadable (:status r)))
      (is (= new (:text r)) "the file is left as the change wrote it")
      (is (= :swallows-untouched (:why r)))
      (is (str/includes? (:note r) "WARNING: this file does not read as Clojure"))
      (is (str/includes? (:note r) "\nNot repaired automatically: the indentation calls for line 4: remove `)]`, but that would put line 5"))
      (is (= :repaired (:status (check/change {:path "src/a.clj" :new-text new :lint? false}))) "a new file: nothing to compare with"))))

(deftest nesting-and-formatter-layout-test
  (let [odd "(ns a)\n\n(defn g [x]\n  (cond\n    (pos? x) 1)\n    :else 2)\n"
        note? #(str/includes? (str (:note (check/change (merge {:path "src/a.clj" :new-text odd :lint? true} %)))) "Check the nesting")]
    (testing "a note stays when the formatter would lay the form out differently"
      (is (note? {:layout (fn [_] "(defn g [x]\n  (cond\n    (pos? x) 1)\n  :else 2)\n")})))
    (testing "a note goes when the formatter lays the form out the same way"
      (is (not (note? {:layout identity}))))
    (testing "a formatter that cannot tell changes nothing"
      (is (note? {:layout (constantly nil)})))
    (testing "nesting notes can be switched off"
      (is (not (note? {:nesting? false}))))))

(def ^:private zprint? (= :ok (#'fmt/load-engine! :zprint)))

(deftest zprint-layouts-test
  (if-not zprint?
    (println "skipped: zprint not installed (bb test:setup)")
    (let [layout (fmt/layout-fn :zprint {})
          nesting? (fn [text] (str/includes? (str (:note (check/change {:path "src/a.clj" :new-text text :layout layout})))
                                             "Check the nesting"))]
      (testing "zprint's own layouts are not reported as nesting mistakes"
        ;; an argument after a list head, indented two places inside `((`
        (is (not (nesting? "(defn f\n  [xs]\n  ((fn [outside] (reduce (fn [acc x] (if (outside x) (conj acc x) acc)) [] xs))\n    (list :a :b :c :d :e :f :g :h :i :j :k :l)))\n")))
        ;; a binding value on the line after a destructuring map
        (is (not (nesting? "(defn f\n  [db]\n  (doseq [{:keys [booking-id start end tenant customer-name customer-email]}\n            (all-bookings-for-tenant-in-range db)]\n    (send! booking-id)))\n"))))
      (testing "real nesting mistakes still are"
        (is (nesting? "(defn f [x]\n  (let [y (g x)]\n    (h y))\n    (k y))\n"))
        (is (nesting? "(defn f [x]\n  (let [y (g x)]\n    (h y)\n  (k y)))\n")))
      (testing "without the formatter's view, the first two would be reported"
        (is (str/includes? (str (:note (check/change {:path "src/a.clj" :new-text "(defn f\n  [xs]\n  ((fn [o] (o xs))\n    (list :a)))\n"})))
                           "Check the nesting"))))))
