(ns formwork.forms-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.forms :as forms]
            [formwork.repair :as repair]))

(def sample
  "(ns a.b
  (:require [c :as d]))

;; helper
(defn ^:private foo
  \"Doc string.
   More.\"
  ([x] (foo x 1))
  ([x y] (+ x y)))

(defmulti area :shape)

(defmethod area :circle [{:keys [r]}]
  (* 3 r r))

(defmethod area :rect [{:keys [w h]}] (* w h))

(def limit 10)

(comment (foo 1))
")

(deftest index-test
  (let [idx (forms/index sample)]
    (is (= ["ns" "defn" "defmulti" "defmethod" "defmethod" "def" "comment"] (map :kind idx)))
    (is (= ["a.b" "foo" "area" "area :circle" "area :rect" "limit" nil] (map :id idx)))
    (let [foo (second idx)]
      (is (= [5 9] [(:start-line foo) (:end-line foo)]))
      (is (= ["[x]" "[x y]"] (:arglists foo)))
      (is (= "Doc string." (:doc foo)))
      (is (:private? foo))
      (is (str/starts-with? (subs sample (:start foo) (:end foo)) "(defn ^:private foo"))
      (is (str/ends-with? (subs sample (:start foo) (:end foo)) "(+ x y)))")))))

(deftest outline-test
  (let [o (forms/outline sample {:path "src/a/b.clj"})]
    (is (str/starts-with? o "src/a/b.clj  (ns a.b)  20 lines"))
    (is (str/includes? o " 5-9   defn foo [x] [x y]  ; Doc string."))
    (is (str/includes? o "defmethod area :circle [{:keys [r]}]"))
    (is (str/includes? (forms/outline "(defn f [x" {:path "x.clj"}) "cannot be outlined"))))

(deftest replace-form-test
  (testing "by name; everything else is untouched"
    (let [{:keys [text form]} (forms/replace-form sample "limit" "(def limit 20)")]
      (is (= (str/replace sample "(def limit 10)" "(def limit 20)") text))
      (is (= 18 (:start-line form)))))
  (testing "defmethod by dispatch value"
    (let [{:keys [text]} (forms/replace-form sample "area :rect" "(defmethod area :rect [{:keys [w h]}]\n  (* 1 w h))")]
      (is (str/includes? text "(* 1 w h))\n\n(def limit 10)"))
      (is (str/includes? text "(* 3 r r))"))))
  (testing "a defmulti and its methods have distinct ids"
    (is (str/includes? (:text (forms/replace-form sample "area" "(defmulti area :kind)")) "(defmulti area :kind)\n\n(defmethod area :circle"))
    (is (str/includes? (:text (forms/replace-form sample "defmethod area :circle" "(def c 1)")) "(def c 1)\n\n(defmethod area :rect")))
  (testing "ambiguity and misses are explained"
    (is (str/includes? (:error (forms/replace-form (str sample "(def limit 11)\n") "limit" "(def x 1)")) "ambiguous"))
    (is (str/includes? (:error (forms/replace-form sample "fooo" "(def x 1)")) "Similar: foo"))
    (is (str/includes? (:error (forms/replace-form sample "nope" "(def x 1)")) "Forms in this file")))
  (testing "new code with a missing closer is repaired, garbage is refused"
    (let [{:keys [text repaired?]} (forms/replace-form sample "limit" "(def limit\n  (+ 1 2")]
      (is repaired?)
      (is (nil? (repair/check text))))
    (is (str/includes? (:error (forms/replace-form sample "limit" "(def limit 1.0/3)")) "does not read"))))

(deftest insert-form-test
  (let [before (:text (forms/insert-form sample "(defn bar [] 1)" {:before "foo"}))
        after (:text (forms/insert-form sample "(defn bar [] 1)" {:after "foo"}))
        end (:text (forms/insert-form sample "(defn bar [] 1)"))]
    (is (str/includes? before ";; helper\n(defn bar [] 1)\n\n(defn ^:private foo"))
    (is (str/includes? after "([x y] (+ x y)))\n\n(defn bar [] 1)\n\n(defmulti area :shape)"))
    (is (str/ends-with? end "(comment (foo 1))\n\n(defn bar [] 1)\n"))
    (is (every? #(nil? (repair/check %)) [before after end]))
    (is (:error (forms/insert-form sample "(defn bar [] 1)" {:after "nope"})))))
