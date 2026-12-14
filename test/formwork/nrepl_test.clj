(ns formwork.nrepl-test
  (:require [clojure.test :refer [deftest is testing]]
            [formwork.fake-nrepl :as fake]
            [formwork.nrepl :as n])
  (:import [java.io ByteArrayInputStream InputStream]))

(defn- stream ^InputStream [^String s] (ByteArrayInputStream. (.getBytes s "UTF-8")))

(defn- trickle
  "A stream that hands out one byte per read, like a fragmented connection."
  ^InputStream [^String s]
  (let [bs (.getBytes s "UTF-8") i (atom 0)]
    (proxy [InputStream] []
      (read
        ([] (if (< @i (alength bs)) (let [b (aget bs @i)] (swap! i inc) (bit-and b 0xff)) -1))
        ([^bytes buf off len]
         (cond (zero? len) 0
               (>= @i (alength bs)) -1
               :else (do (aset-byte buf (int off) (aget bs @i)) (swap! i inc) 1)))))))

(defn- kind [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:formwork.nrepl/kind (ex-data e)))))

(deftest reading-bencode
  (testing "whole and fragmented messages read alike"
    (let [s "d2:id3:abc6:statusl4:donee5:valuei42ee"]
      (is (= {"id" "abc" "status" ["done"] "value" 42} (n/read-message (stream s))))
      (is (= {"id" "abc" "status" ["done"] "value" 42} (n/read-message (trickle s))))))
  (testing "two messages in a row; then the end of the stream between messages"
    (let [in (stream "d1:ai1eed1:ai2ee")]
      (is (= {"a" 1} (n/read-message in)))
      (is (= {"a" 2} (n/read-message in)))
      (is (= :closed (kind #(n/read-message in))))))
  (testing "a message cut off is truncated, not closed"
    (is (= :truncated (kind #(n/read-message (stream "d2:id3:ab"))))))
  (testing "malformed input"
    (is (= :malformed (kind #(n/read-message (stream "x")))))
    (is (= :malformed (kind #(n/read-message (stream "di1ei2ee")))))   ; a key that is not a string
    (is (= :malformed (kind #(n/read-message (stream "l1:ae")))))      ; not a map
    (is (= :malformed (kind #(n/read-message (stream "d1:ai12x3ee")))))
    (is (= :malformed (kind #(n/read-message (stream "d1:a99999999999:xe"))))))
  (testing "bounds: depth, items, and long strings cut with the rest dropped"
    (let [lim (assoc n/limits :depth 3 :items 3 :string-bytes 4)]
      (is (= :too-large (kind #(n/read-message (stream "d1:alllleeeee") lim))))
      (is (= :too-large (kind #(n/read-message (stream "d1:ali1ei2ei3ei4eee") lim))))
      (let [in (stream "d5:value10:0123456789ed1:ai1ee")
            m (n/read-message in lim)]
        (is (= "0123" (get m "value")))
        (is (= #{"value"} (:formwork.nrepl/cut m)))
        (is (= {"a" 1} (n/read-message in lim)) "the next message is read correctly after the dropped bytes"))))
  (testing "encoding round trip"
    (let [m {"op" "eval" "code" "(+ 1 2) ;; ü" "n" 3 "l" ["a" 1] "m" {"k" "v"}}]
      (is (= m (n/read-message (ByteArrayInputStream. (n/encode m))))))))

(defn- with-fake [respond f]
  (let [srv (fake/start! respond)]
    (try (let [c (n/connect "127.0.0.1" (:port srv) {})]
           (try (f srv c) (finally (n/close! c))))
         (finally ((:stop srv))))))

(defn- dl [ms] (+ (n/now-ms) ms))

(deftest replies-are-correlated-by-id
  (with-fake (fake/basic (fn [_] [{"id" "someone-else" "value" "99" "status" ["done"]}
                                  {"out" "hello\n"}
                                  {"value" "3"}
                                  {"status" ["done"]}]))
    (fn [_ c]
      (let [r (n/evaluate! c {:sid "s" :code "(+ 1 2)" :deadline (dl 3000)})]
        (is (= :completed (:outcome r)))
        (is (= ["3"] (:values r)) "the reply to another id is not taken")
        (is (= "hello\n" (:out r)))
        (is (= 1 @(:ignored c)))))))

(deftest exceptions-and-refusals
  (with-fake (fake/basic (fn [m] (if (= "boom" (get m "code"))
                                   [{"err" "Execution error\n"} {"ex" "class java.lang.ArithmeticException" "root-ex" "class java.lang.ArithmeticException" "status" ["eval-error"]} {"status" ["done"]}]
                                   [{"status" ["namespace-not-found" "done" "error"]}])))
    (fn [_ c]
      (is (= :exception (:outcome (n/evaluate! c {:sid "s" :code "boom" :deadline (dl 3000)}))))
      (is (= :error (:outcome (n/evaluate! c {:sid "s" :code "x" :ns "nope" :deadline (dl 3000)})))))))

(deftest a-deadline-interrupts-only-its-own-evaluation
  (testing "the server confirms the interrupt"
    (let [pending (atom nil)]
      (with-fake (fake/basic (fn [m] (reset! pending (get m "id")) :silent))
        (fn [srv c]
          ;; the fake's interrupt answer goes to the interrupt; the eval's end arrives separately
          (let [r (future (n/evaluate! c {:sid "s" :code "(loop [] (recur))" :deadline (dl 300) :grace-ms 2000}))]
            (Thread/sleep 600)
            (let [i (last (filter #(= "interrupt" (get % "op")) @(:received srv)))]
              (is (= @pending (get i "interrupt-id")) "the interrupt names formwork's own evaluation")
              (is (= "s" (get i "session"))))
            (is (= :unconfirmed (:outcome (deref r 5000 :hung))) "no end of the evaluation within the grace period: unconfirmed"))))))
  (testing "the evaluation ends after the interrupt: interrupted"
    (with-fake (fn [m]
                 (case (get m "op")
                   "eval" :silent
                   "interrupt" [{"status" ["done"]} {"id" (get m "interrupt-id") "status" ["interrupted" "done"]}]
                   [{"status" ["done"]}]))
      (fn [_ c]
        (let [r (n/evaluate! c {:sid "s" :code "x" :deadline (dl 200) :grace-ms 2000})]
          (is (= :interrupted (:outcome r)))
          (is (= :deadline (get-in r [:interrupt :reason])))))))
  (testing "a server without interrupt: formwork only stops waiting"
    (with-fake (fake/basic (fn [_] :silent) {:ops ["describe" "clone" "close" "eval"]})
      (fn [srv c]
        (let [r (n/evaluate! c {:sid "s" :code "x" :deadline (dl 200) :interrupt? false})]
          (is (= :unconfirmed (:outcome r)))
          (Thread/sleep 100)
          (is (not-any? #{"interrupt"} (fake/ops-received srv))))))))

(deftest output-is-bounded
  (with-fake (fn [m]
               (case (get m "op")
                 "eval" (vec (repeat 50 {"out" (apply str (repeat 1000 "x"))}))
                 "interrupt" [{"status" ["done"]} {"id" (get m "interrupt-id") "status" ["interrupted" "done"]}]
                 [{"status" ["done"]}]))
    (fn [srv c]
      (let [r (n/evaluate! c {:sid "s" :code "(dotimes [_ 1e9] (print \"x\"))" :deadline (dl 3000) :grace-ms 2000})]
        (is (= 12000 (count (:out r))))
        (is (contains? (:cut r) :output))
        (is (= :output (get-in r [:interrupt :reason])))
        (is (some #{"interrupt"} (fake/ops-received srv)))))))

(deftest values-exceptions-and-messages-are-bounded
  (testing "more than 100 values for one form are cut"
    (with-fake (fn [m] (case (get m "op")
                         "eval" (conj (vec (repeat 150 {"value" "1"})) {"status" ["done"]})
                         [{"status" ["done"]}]))
      (fn [_ c]
        (let [r (n/evaluate! c {:sid "s" :code "x" :deadline (dl 3000) :grace-ms 500})]
          (is (= 100 (count (:values r))))
          (is (contains? (:cut r) :values))))))
  (testing "an exception's text is cut to the value bound"
    (with-fake (fn [m] (case (get m "op")
                         "eval" [{"ex" (apply str (repeat 10000 "e")) "root-ex" (apply str (repeat 10000 "r"))} {"status" ["eval-error" "done"]}]
                         [{"status" ["done"]}]))
      (fn [_ c]
        (let [r (n/evaluate! c {:sid "s" :code "x" :deadline (dl 3000)})]
          (is (= [3000 3000] [(count (:ex r)) (count (:root-ex r))]))))))
  (testing "so does one of many small values: every value counts, also an empty string"
    (is (= :too-large (kind #(n/read-message (ByteArrayInputStream.
                                              (n/encode {"a" (vec (repeat 9000 (vec (repeat 5 ""))))}))))))
    (is (map? (n/read-message (ByteArrayInputStream. (n/encode {"a" (vec (repeat 5000 ""))}))))
        "a list of thousands of values is still fine"))
  (testing "a message keeping more than 1 MiB in all ends the connection"
    (is (= :too-large (kind #(n/read-message (ByteArrayInputStream.
                                              (n/encode (into {} (for [i (range 8)] [(str "k" i) (apply str (repeat 200000 "a"))]))))))))))

(deftest a-broken-connection-is-lost-and-not-retried
  (with-fake (fake/basic (fn [_] :close))
    (fn [srv c]
      (let [r (n/evaluate! c {:sid "s" :code "(+ 1 1)" :deadline (dl 3000)})]
        (is (= :lost (:outcome r)))
        (is (= 1 (count (filter #{"eval"} (fake/ops-received srv)))) "exactly one eval was sent"))))
  (testing "an unreadable answer ends the connection: lost"
    (with-fake (fake/basic (fn [_] [(.getBytes "zzz" "UTF-8")]))
      (fn [_ c]
        (is (= :lost (:outcome (n/evaluate! c {:sid "s" :code "1" :deadline (dl 3000)}))))))))

(deftest sessions
  (with-fake (fake/basic (fn [_] [{"value" "1" "status" ["done"]}]))
    (fn [_ c]
      (let [d (n/describe c (dl 2000))
            s (n/clone! c (dl 2000))]
        (is (contains? (:ops d) "interrupt"))
        (is (= "fake" (get-in d [:versions "nrepl"])))
        (is (= #{s} (n/ls-sessions c (dl 2000))))
        (is (n/close-session! c s (dl 2000)))
        (is (= #{} (n/ls-sessions c (dl 2000))))))))
