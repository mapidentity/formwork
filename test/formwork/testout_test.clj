(ns formwork.testout-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.testout :as testout]))

(def passing "\nRunning tests in #{\"test\"}\n\nTesting a.core-test\n\nRan 4 tests containing 16 assertions.\n0 failures, 0 errors.\n")

(def failing
  (str "\nRunning tests in #{\"test\"}\n\nTesting a.core-test\n\n"
       "FAIL in (adds) (core_test.clj:7)\nsmall numbers\nexpected: (= 3 (a/add 1 1))\n  actual: (not (= 3 2))\n\n"
       "ERROR in (divides) (core_test.clj:12)\nUncaught exception, not in assertion.\nexpected: nil\n"
       "  actual: java.lang.ArithmeticException: Divide by zero\n"
       " at clojure.lang.Numbers.divide (Numbers.java:190)\n"
       "    a.core$div.invokeStatic (core.clj:9)\n"
       "    a.core$div.invoke (core.clj:8)\n"
       "    a.core_test$fn__211.invokeStatic (core_test.clj:12)\n"
       "    clojure.test$test_var$fn__9894.invoke (test.clj:717)\n"
       "    clojure.lang.AFn.run (AFn.java:22)\n"
       "    java.lang.Thread.run (Thread.java:1583)\n\n"
       "Ran 2 tests containing 2 assertions.\n1 failures, 1 errors.\n"))

(def load-error
  (str "\nRunning tests in #{\"test\"}\nSyntax error compiling at (a/core.clj:9:3).\nUnable to resolve symbol: foo in this context\n\n"
       "Full report at:\n/tmp/clojure-1234.edn\n"))

(deftest compact-test
  (testing "all passed: one line"
    (is (= "Ran 4 tests containing 16 assertions: all passed." (:text (testout/compact passing))))
    (is (:pass? (testout/compact passing))))
  (testing "failures keep expected/actual; errors keep the exception and project frames only"
    (let [{:keys [text pass? summary]} (testout/compact failing)]
      (is (false? pass?))
      (is (= {:tests 2 :assertions 2 :failures 1 :errors 1} summary))
      (is (str/includes? text "FAIL in (adds) (core_test.clj:7)"))
      (is (str/includes? text "actual: (not (= 3 2))"))
      (is (str/includes? text "java.lang.ArithmeticException: Divide by zero"))
      (is (str/includes? text "a.core$div.invokeStatic (core.clj:9)"))
      (is (not (str/includes? text "clojure.test$test_var")))
      (is (not (str/includes? text "Thread.run")))))
  (testing "load failures keep the compiler message and drop the report path"
    (let [{:keys [text pass?]} (testout/compact load-error)]
      (is (false? pass?))
      (is (str/includes? text "Unable to resolve symbol: foo"))
      (is (not (str/includes? text "/tmp/clojure-")))))
  (testing "many failures are capped"
    (let [many (str (apply str (for [i (range 20)] (str "FAIL in (t" i ") (x_test.clj:" i ")\nexpected: 1\n  actual: 2\n\n")))
                    "Ran 20 tests containing 20 assertions.\n20 failures, 0 errors.\n")
          text (:text (testout/compact many))]
      (is (str/includes? text "… and 12 more failing assertions")))))

(deftest watchdog-report-test
  (testing "a run stopped by the watchdog keeps the watchdog's report and the failures before it"
    (let [out (str "Running tests in #{\"test\"}\n\nTesting kv.cache-test\n\n"
                   "FAIL in (a-test) (cache_test.clj:9)\nexpected: (= 1 2)\n  actual: (not (= 1 2))\n\n"
                   "TEST STALLED in kv.cache-test/hanging-test (running for 20 s): it waits for something that never happens - nothing in the JVM has used the CPU for 20 s. The run was stopped.\n"
                   "Threads inside project code:\n"
                   "  thread \"main\" - deref of a promise that nobody has delivered\n"
                   "      kv.cache/fetch! (cache.clj:27)\n")
          {:keys [text pass? stopped? summary]} (testout/compact out)]
      (is (false? pass?))
      (is (true? stopped?))
      (is (nil? summary))
      (is (clojure.string/includes? text "FAIL in (a-test)"))
      (is (clojure.string/includes? text "TEST STALLED in kv.cache-test/hanging-test"))
      (is (clojure.string/includes? text "kv.cache/fetch! (cache.clj:27)"))
      (is (not (clojure.string/includes? text "did not run to completion"))))))
