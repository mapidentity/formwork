(ns formwork.verify-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.verify :as verify]))

(def passing "Running tests in #{\"test\"}\n\nTesting a.core-test\n\nRan 3 tests containing 7 assertions.\n0 failures, 0 errors.\n")

(defn failing [& blocks]
  (str "Running tests in #{\"test\"}\n\nTesting a.core-test\n\n"
       (str/join "\n" blocks)
       "\nRan 3 tests containing 7 assertions.\n" (count blocks) " failures, 0 errors.\n"))

(defn fail-block [test line expected actual]
  (str "FAIL in (" test ") (core_test.clj:" line ")\nexpected: " expected "\n  actual: " actual "\n"))

(def b1 (fail-block "a-test" 10 "(= 1 (f 1))" "(not (= 1 2))"))
(def b2 (fail-block "b-test" 20 "(= 2 (g 1))" "(not (= 2 3))"))

(deftest report-test
  (testing "all pass: one line"
    (let [r (verify/report passing nil {})]
      (is (= :pass (:status r)))
      (is (= "Tests were run automatically after your changes: all 3 pass (7 assertions)." (:note r)))))
  (testing "first failing run: totals and details"
    (let [r (verify/report (failing b1 b2) nil {})]
      (is (= :fail (:status r)))
      (is (= ["a-test" "b-test"] (:names r)))
      (is (str/starts-with? (:note r) "Tests were run automatically after your changes: 2 failures, 0 errors in 2 of 3 tests."))
      (is (str/includes? (:note r) "FAIL in (a-test)"))
      (is (str/includes? (:note r) "FAIL in (b-test)"))))
  (testing "same failures again, at shifted lines: one line, no details"
    (let [r1 (verify/report (failing b1 b2) nil {})
          r2 (verify/report (failing (fail-block "a-test" 14 "(= 1 (f 1))" "(not (= 1 2))")
                                     (fail-block "b-test" 24 "(= 2 (g 1))" "(not (= 2 3))"))
                            r1 {})]
      (is (= "Tests were run automatically after your changes: no change - still 2 failures, 0 errors in 2 of 3 tests (a-test, b-test)."
             (:note r2)))))
  (testing "one fixed, one new: delta and only the new details"
    (let [r1 (verify/report (failing b1 b2) nil {})
          b3 (fail-block "c-test" 30 "(= 3 (h 1))" "(not (= 3 4))")
          r2 (verify/report (failing b2 b3) r1 {})]
      (is (str/includes? (:note r2) "(newly failing: c-test; now passing: a-test)"))
      (is (str/includes? (:note r2) "FAIL in (c-test)"))
      (is (not (str/includes? (:note r2) "FAIL in (b-test)")))
      (is (str/includes? (:note r2) "… and 1 more failing assertion, 1 of them unchanged."))))
  (testing "a changed failure of the same test is shown again"
    (let [r1 (verify/report (failing b1) nil {})
          r2 (verify/report (failing (fail-block "a-test" 10 "(= 1 (f 1))" "(not (= 1 5))")) r1 {})]
      (is (str/includes? (:note r2) "(not (= 1 5))"))))
  (testing "code that does not load"
    (let [out "Running tests in #{\"test\"}\nSyntax error compiling at (a/core.clj:6:34).\nUnable to resolve symbol: foo in this context\n\nFull report at:\n/tmp/clojure-1.edn\n"
          r (verify/report out {:names ["a-test"]} {})]
      (is (= :load-error (:status r)))
      (is (nil? (:names r)) "an incomplete run does not replace what is known")
      (is (= (str "Tests were run automatically after your changes, but the code does not load:\n"
                  "Syntax error compiling at (a/core.clj:6:34).\nUnable to resolve symbol: foo in this context")
             (:note r))))))

(deftest seen-run-test
  (testing "a complete report"
    (is (= ["a-test" "b-test"] (:names (verify/seen-run (failing b1 b2))))))
  (testing "only the summary visible (| tail): the failing tests are unknown"
    (let [r (verify/seen-run "Ran 3 tests containing 7 assertions.\n2 failures, 0 errors.\n")]
      (is (nil? (:names r)))
      (is (empty? (:shown r)))))
  (testing "a passing run"
    (is (= [] (:names (verify/seen-run passing))))
    (is (= [] (:names (verify/seen-run "Ran 3 tests containing 7 assertions: all passed.")))))
  (testing "no test output"
    (is (nil? (verify/seen-run "hello")))))

(deftest full-suite-command-test
  (is (verify/full-suite-command? "clojure -M:test"))
  (is (verify/full-suite-command? "cd /x && sed -i 's/a/b/' f.clj && clojure -M:test 2>&1 | tail -5"))
  (is (not (verify/full-suite-command? "clojure -M:test -n a.core-test")))
  (is (not (verify/full-suite-command? "clojure -M:test -v a.core-test/x 2>&1 | tail")))
  (is (not (verify/full-suite-command? "clojure -M -e '(+ 1 2)'")))
  (is (not (verify/full-suite-command? "ls test"))))
