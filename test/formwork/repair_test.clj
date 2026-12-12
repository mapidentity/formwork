(ns formwork.repair-test
  (:require [clojure.string :as str]
            [formwork.repair :as repair]
            [clojure.test :refer [deftest is testing]]))

(deftest check-test
  (testing "valid code"
    (is (nil? (repair/check "(defn f [x] (inc x))")))
    (is (nil? (repair/check "")))
    (is (nil? (repair/check "{:a 1 :b #{1 2}} #_(ignored) ; comment")))
    (is (nil? (repair/check "(ns a (:require [b :as c])) ::c/k `(x ~y ~@z) #(+ % 1) #'v @a ^:m [] #\"re\\d\" \\( \\newline")))
    (is (nil? (repair/check "#?(:clj (foo) :cljs (bar)) #?@(:clj [1 2])")))
    (is (nil? (repair/check "(def s \"a ) ] } string with delimiters\")")))
    (is (nil? (repair/check "#inst \"2024-01-01\" #my/tag {:a 1}"))))
  (testing "delimiter errors"
    (is (= :delimiter (:kind (repair/check "(defn f [x] (inc x)"))))
    (is (= :delimiter (:kind (repair/check "(defn f [x] (inc x)))"))))
    (is (= :delimiter (:kind (repair/check "{:a [1 2}"))))
    (is (= "(" (get-in (repair/check "(a\n  (b c)") [:opened :delimiter]))))
  (testing "errors inside a reader-conditional branch for another platform are found"
    (is (= :delimiter (:kind (repair/check "#?(:clj 1 :cljs (foo [)))")))))
  (testing "other syntax errors"
    (is (= :syntax (:kind (repair/check "(def x 1.0/3)"))))
    (is (= :syntax (:kind (repair/check "{:a 1 :b}"))))
    (is (= :syntax (:kind (repair/check "#{1 1}"))))))

(deftest repair-test
  (testing "already valid code is left alone"
    (is (= {:status :ok} (repair/repair "(defn f [x]\n(inc x))")) "even when badly indented"))
  (testing "missing closers are inferred from indentation"
    (let [bad "(defn f [x]\n  (let [y (inc x)\n        z (fn [a]\n            (* a 2)\n    (+ y (z 1))))\n"
          {:keys [status text summary changes]} (repair/repair bad)]
      (is (= :repaired status))
      (is (= "(defn f [x]\n  (let [y (inc x)\n        z (fn [a]\n            (* a 2))]\n    (+ y (z 1))))\n" text))
      (is (= [{:line 4 :added ")]"}] changes))
      (is (= "line 4: added `)]`" summary))))
  (testing "every change is reported with its line"
    (let [bad "(ns x)\n\n(defn f [xs]\n  (let [a (first xs)\n        b (second xs]\n    (if (> a b)\n      :a\n      :b))\n\n(defn g [x]\n  (inc x)))\n"
          {:keys [changes summary text]} (repair/repair bad)]
      (is (= [{:line 5 :added ")"} {:line 8 :added ")"} {:line 11 :removed ")"}] changes))
      (is (= "line 5: added `)`; line 8: added `)`; line 11: removed `)`" summary))
      (is (= (count (clojure.string/split-lines bad)) (count (clojure.string/split-lines text))) "line numbers are stable")))
  (testing "surplus closers are removed"
    (let [{:keys [status text]} (repair/repair "(defn f [x]\n  (inc x)))\n\n(def y 1)\n")]
      (is (= :repaired status))
      (is (= "(defn f [x]\n  (inc x))\n\n(def y 1)\n" text))))
  (testing "wrong closer type"
    (let [{:keys [status text]} (repair/repair "(def m {:a 1 :b [1 2})\n")]
      (is (= :repaired status))
      (is (= "(def m {:a 1 :b [1 2]})\n" text))))
  (testing "non-delimiter syntax errors are not touched"
    (is (= :failed (:status (repair/repair "(def x 1.0/3)")))))
  (testing "delimiters inside strings and comments are not counted"
    (is (= {:status :ok} (repair/repair "(def s \"(((\") ; ((("))))
  (testing "character literals from other languages are explained, not balanced away"
    (let [bad "(defn f [c]\n  (cond\n    (= '[' c) :open\n    (= ']' c) :close))\n"
          r (repair/repair bad)]
      (is (= :failed (:status r)))
      (is (clojure.string/includes? (repair/describe (:error r)) "`'['` is not a character literal"))))
  (testing "a block that needs changes in many places is not repaired"
    (let [bad "(defn f [x]\n  (let [a (inc x]\n        b (dec x]\n        c (* x 2]\n    (+ a b c)))\n"]
      (is (= :failed (:status (repair/repair bad))))
      (is (= :repaired (:status (repair/repair bad nil {:max-lines-per-block 5}))))))
  (testing "a repaired text always reads"
    (doseq [bad ["(a (b (c" "(a [b {c" "(let [x 1\n  (inc x))" "((((" ")" "(a))(b"]]
      (let [r (repair/repair bad)]
        (is (#{:repaired :failed} (:status r)))
        (when (= :repaired (:status r))
          (is (nil? (repair/check (:text r))) bad))))))

(deftest trail-only-repair-test
  (testing "closers in the middle of a line are never moved"
    ;; `actual` is one column deeper than convention; parinferish would pull `args` and the
    ;; next line into the destructuring vector
    (let [bad "(defn f [args]\n  (let [[path lo hi] args\n         actual (lookup path)]\n    (leaf actual))\n"
          {:keys [status text summary]} (repair/repair bad)]
      (is (= :repaired status))
      (is (= "line 4: added `)`" summary))
      (is (= (str (subs bad 0 (dec (count bad))) ")\n") text))))
  (testing "a wrapped function body: one closer at the end of the body"
    (let [bad (str "(defn evaluate [facts rule]\n"
                   "  (letfn [(eval-rule\n"
                   "            ([rule] (eval-rule rule facts))\n"
                   "            ([rule facts]\n"
                   "             (let [[op & args] rule]\n"
                   "              (case op\n"
                   "                :a (let [[path lo hi] args\n"
                   "                         actual (get facts path)]\n"
                   "                     (<= lo actual hi))\n"
                   "                (throw (ex-info \"Unknown\" {:rule rule})))))]\n"
                   "    (eval-rule rule)))\n")
          {:keys [status summary]} (repair/repair bad)]
      (is (= :repaired status))
      (is (= "line 10: added `)`" summary))))
  (testing "an unmatched closer in the middle of a line cannot be decided by indentation"
    (let [r (repair/repair "(defn f [x]\n  (foo x]) (bar)\n  (baz))\n")]
      (is (= :failed (:status r)))
      (is (= :midline-closer (:why r)))))
  (testing "a top-level form that ends in the middle of a line, with code after it"
    (is (= :form-ends-midline (:why (repair/repair "(defn f [x]\n  (foo x)) (bar)\n  (baz))\n")))))
  (testing "closers dangling on their own lines stay where they are"
    (let [{:keys [status text]} (repair/repair "(def m\n  {:a 1\n   :b [1 2\n  }\n  )\n")]
      (is (= :repaired status))
      (is (= "(def m\n  {:a 1\n   :b [1 2]\n  }\n  )\n" text))))
  (testing "a closer goes before a trailing comment"
    (is (= "(defn f [x]\n  (foo x) ; why\n  (bar x))\n"
           (:text (repair/repair "(defn f [x]\n  (foo x ; why\n  (bar x))\n")))))
  (testing "delimiters in strings, comments and character literals are not counted"
    (is (= "(defn f [x]\n  (str \"a ( b\" \\( x) ; ((\n  (bar \\) x))\n"
           (:text (repair/repair "(defn f [x]\n  (str \"a ( b\" \\( x ; ((\n  (bar \\) x))\n")))))
  (testing "tabs make columns unreliable"
    (is (= :tabs (:why (repair/repair "(defn f [x]\n\t(foo x)\n")))))
  (testing "an unterminated string is not a delimiter problem"
    (is (= :failed (:status (repair/repair "(defn f [x]\n  (str \"abc x)\n"))))))

(deftest untouched-lines-test
  ;; with the text before the change, a repair may not pull lines the change did not touch into
  ;; a form the change wrote complete
  (testing "a new line written complete, the old continuation lines left to delete next"
    (let [before (str "(defn total [order]\n"
                      "  (let [items (:items order)\n"
                      "        price (reduce +\n"
                      "                      (map :price items))\n"
                      "        tax (* price 0.21)]\n"
                      "    (+ price tax)))\n")
          after (str "(defn total [order]\n"
                     "  (let [items (:items order)\n"
                     "        price (sum-prices items)\n"
                     "        ;; to delete\n"
                     "                      (map :price items))\n"
                     "        tax (* price 0.21)]\n"
                     "    (+ price tax)))\n")
          r (repair/repair after "a.clj" {:before before})]
      (is (= :failed (:status r)))
      (is (= :swallows-untouched (:why r)))
      (is (= {:lines [5] :form {:line 3 :text "(sum-prices items)"}} (:swallowed r)))
      (is (= "line 3: removed `)`" (:proposed r)))
      (is (= (str "Not repaired automatically: the indentation calls for line 3: remove `)`, but that would put line 5, "
                  "which this change did not touch, inside `(sum-prices items)` (line 3), a form the change wrote complete. "
                  "If line 5 is left over from before, delete it; if it belongs inside that form, make that change yourself.")
             (repair/describe-refusal r)))
      (is (= :repaired (:status (repair/repair after "a.clj"))) "without the text before, as before")))
  (testing "a new test written complete over the first line of an old one"
    (let [before "(deftest a-test\n  (let [x 1]\n    (is (= 1 x))))\n"
          after "(deftest b-test\n  (is (= 2 2)))\n  (let [x 1]\n    (is (= 1 x))))\n"
          r (repair/repair after "a_test.clj" {:before before})]
      (is (= :swallows-untouched (:why r)))
      (is (= {:lines [3 4] :form {:line 1 :text "(deftest b-test"}} (:swallowed r)))
      (is (str/includes? (repair/describe-refusal r) "If lines 3–4 are left over from before, delete them; if they belong inside"))))
  (testing "repairs that keep the lines the change did not touch where they were still happen"
    (let [before "(defn f [x]\n  (let [y (inc x)]\n    (foo y)\n    (bar y)))\n"]
      (is (= "(defn f [x]\n  (let [y (inc x)]\n    (foo (baz y))\n    (bar y)))\n"
             (:text (repair/repair "(defn f [x]\n  (let [y (inc x)]\n    (foo (baz y)\n    (bar y)))\n" "a.clj" {:before before})))
          "a closer missing on the changed line"))
    (let [before "(defn f [x]\n  (let [y 1]\n    (foo y)))\n"]
      (is (= "(defn f [x]\n  (let [y 2]\n    (foo y)))\n"
             (:text (repair/repair "(defn f [x]\n  (let [y 2])\n    (foo y)))\n" "a.clj" {:before before})))
          "a closer too many on a rewritten line whose form keeps its head and name"))
    (let [before "(deftest t\n  (let [app (make)]\n    (is (= 1 (foo app)))))\n"]
      (is (= "(deftest t\n    (is (= 1 (foo app))))\n"
             (:text (repair/repair "(deftest t\n    (is (= 1 (foo app)))))\n" "a_test.clj" {:before before})))
          "a wrapping form removed, its closer forgotten"))
    (let [before "(defn f [x]\n  (foo x)\n  (bar x))\n"]
      (is (= "(defn f [x]\n  (foo x)\n  (bar x))\n\n(defn g [y]\n  (h y))\n"
             (:text (repair/repair (str before "\n(defn g [y]\n  (h y)))\n") "a.clj" {:before before})))
          "a new form with a closer too many"))
    (is (= :repaired (:status (repair/repair "(defn f [x]\n  (let [y (g x)])\n    (h y)))\n" "a.clj"
                                             {:before "(defn f [x]\n  (let [y (g x)]\n    (h y)))\n"})))
        "the edit added the closer, but the form it reopens held those lines before"))
  (testing "a text before that does not read is no evidence"
    (is (= :repaired (:status (repair/repair "(defn f [x]\n  (h x)))\n" "a.clj" {:before "(defn f [x]\n  (h x\n"}))))))

(deftest block-scoped-repair-test
  (testing "healthy blocks are kept byte-for-byte, even when their indentation is misleading"
    (let [healthy "(defn g []\n  (if 1\n    2\n  3))\n"       ; valid, but parinfer would restructure it
          broken "(defn f [x]\n  (let [y 1]\n    (+ x y))\n"
          {:keys [status text blocks]} (repair/repair (str healthy "\n" broken "\n" healthy))]
      (is (= :repaired status))
      (is (= (str healthy "\n" "(defn f [x]\n  (let [y 1]\n    (+ x y)))\n" "\n" healthy) text))
      (is (= [{:line 6}] blocks))))
  (testing "a multi-line string with a flush-left line does not split a block"
    (let [doc "(defn f\n  \"Example:\n(f 1) => 2\"\n  [x] x)\n"
          {:keys [status text]} (repair/repair (str doc "(def a [1 2)\n"))]
      (is (= :repaired status))
      (is (= (str doc "(def a [1 2])\n") text)))))

(deftest indentation-mismatch-test
  (is (= [] (repair/indentation-mismatches "(defn f [x]\n  (inc x))\n")))
  (testing "a cond clause that fell out of its cond"
    (let [[m :as ms] (repair/indentation-mismatches "(ns a)\n\n(defn g [x]\n  (cond\n    (pos? x) 1)\n    :else 2)\n")]
      (is (= 1 (count ms)))
      (is (= 6 (:line m)))
      (is (= "line 6 `:else 2)` is indented as part of `(cond` (line 4), but the delimiters end that form on line 5."
             (:text m)))))
  (testing "a form that swallowed what follows it"
    (let [[m] (repair/indentation-mismatches "(defn f [x]\n  (let [y 1]\n    (foo y)\n  (bar x)))\n")]
      (is (= "line 4 `(bar x)))` is indented as if `(let [y 1]` (line 2) had ended before it, but by the delimiters it is still inside that form."
             (:text m)))))
  (testing "the identity of a mismatch does not depend on line numbers"
    (let [odd "(defn g [x]\n  (cond\n    (pos? x) 1)\n    :else 2)\n"]
      (is (= (map :key (repair/indentation-mismatches odd))
             (map :key (repair/indentation-mismatches (str "(ns a)\n\n(def k 1)\n\n" odd)))))))
  (testing "a closer in the middle of a line is not an indentation question"
    (is (= [] (repair/indentation-mismatches
               "(defn f [args]\n  (let [[path lo hi] args\n         actual (lookup path)]\n    (leaf actual)))\n"))))
  (is (nil? (repair/indentation-mismatches "(defn f [x") ) "only for text that reads"))

(deftest runaway-string-test
  (testing "an odd number of quotes is located where the pairing goes wrong, not where the reader stops"
    (doseq [[text row] [["(ns demo.core)\n\n(defn greet [name]\n  (str \"Hello, name))\n\n(defn add [a b]\n  (println \"adding\" a b)\n  (+ a b))\n" 4]
                        ["(ns demo.core)\n\n(defn f [x]\n  (let [s \"abc]\n    (println \"x is\" x)\n    (str s x)))\n" 4]
                        ["(defn g [x]\n  (str \"a\" x \"b))\n\n(defn h [] (println \"done\"))\n" 2]]]
      (let [err (repair/check text "x.clj")]
        (is (= [:string row] [(:kind err) (:row err)]))
        (is (str/includes? (repair/describe err) "a quote is missing or one too many"))
        (is (str/includes? (repair/describe err) "the reader stopped at")))))
  (testing "a regex too"
    (let [err (repair/check "(ns d)\n\n(def pattern #\"[a-z]+)\n\n(defn f [s] (re-find pattern s))\n" "x.clj")]
      (is (= [:string 3 14] [(:kind err) (:row err) (:col err)]))
      (is (str/includes? (repair/describe err) "in the regex at 3:14"))))
  (testing "a regex that does not compile is located"
    (let [err (repair/check "(ns d)\n\n(def p #\"[a-z\")\n" "x.clj")]
      (is (= [:syntax 3 8] [(:kind err) (:row err) (:col err)]))
      (is (str/includes? (repair/describe err) "invalid regex: Unclosed character class"))))
  (testing "multi-line docstrings with examples are not taken for code"
    (let [err (repair/check "(defn f\n  \"Returns x.\n   Example: (f 1) => 1\"\n  [x]\n  x)\n\n(defn g [x]\n  (str \"a\" x \"b))\n\n(defn h [] 1)\n" "x.clj")]
      (is (= 8 (:row err)))))
  (testing "quotes that pair up are not blamed"
    (is (= :delimiter (:kind (repair/check "(defn f [x]\n  (str \"a\" x)\n" "x.clj")))))
  (testing "a foreign character literal is named only where it is code"
    (is (str/includes? (:hint (repair/check "(defn f [c] (= c '('))" "x.clj")) "not a character literal"))
    (is (str/includes? (:hint (repair/check "(defn f [c] (= c '\"'))" "x.clj")) "not a character literal"))
    (is (nil? (:hint (repair/check "(defn f\n  \"Not '(' but \\\\(.\"\n  [c] (= c \\()" "x.clj")))))
  (testing "never repaired by balancing delimiters"
    (is (= :unterminated-string (:why (repair/repair "(defn g [x]\n  (str \"a\" x \"b))\n\n(defn h [] 1)\n" "x.clj"))))))
