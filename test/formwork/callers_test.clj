(ns formwork.callers-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.callers :as callers]
            [formwork.lint :as lint]))

(defn- changed [before after & [filename]]
  (let [f (or filename "src/a.clj")]
    (callers/changed-vars (lint/definitions before f nil) (lint/definitions after f nil))))

(deftest changed-vars-test
  (let [a "(ns a)\n(defn f [x] x)\n(defn- p [x] x)\n(def v 1)\n(defmacro m [x] x)\n(defrecord R [a])\n"]
    (testing "what other files cannot see is no change"
      (is (nil? (changed a a)))
      (is (nil? (changed a (str/replace a "[x] x)\n(defn-" "[y] (inc y))\n(defn-"))) "a body, a parameter's name")
      (is (nil? (changed a (str/replace a "p [x]" "p [x y]"))) "a private function")
      (is (nil? (changed a (str a "(defn- g [x] x)\n"))) "a new private function")
      (is (nil? (changed a (str "(ns a)\n(declare f)\n" (subs a 7)))) "a declaration"))
    (testing "arities, names, visibility, macro or function"
      (is (= {"a" #{"f"}} (changed a (str/replace a "f [x]" "f [x y]"))))
      (is (= {"a" #{"f"}} (changed a (str/replace a "f [x]" "f [x & more]"))))
      (is (= {"a" #{"f" "g"}} (changed a (str/replace a "defn f" "defn g"))))
      (is (= {"a" #{"g"}} (changed a (str a "(defn g [x] x)\n"))) "a new var: its caller may be there already")
      (is (= {"a" #{"f"}} (changed a (str/replace a "defn f" "defn- f"))))
      (is (= {"a" #{"v"}} (changed a (str/replace a "(def v 1)\n" ""))))
      (is (= {"a" #{"m"}} (changed a (str/replace a "defmacro m" "defn m"))))
      (is (= {"a" #{"->R"}} (changed a (str/replace a "R [a]" "R [a b]"))) "a record's constructor"))
    (testing "per platform in a .cljc file"
      (let [c "(ns a)\n#?(:clj (defn f [x] x) :cljs (defn f [x] x))\n"]
        (is (nil? (changed c c "src/a.cljc")))
        (is (= {"a" #{"f"}} (changed c (str/replace c ":cljs (defn f [x]" ":cljs (defn f [x y]") "src/a.cljc")))))))

(defn- broken
  "What changing src/app/a.clj from `before` to `after` breaks in `files` ({path text})."
  [before after files & [opts]]
  (let [root (fs/create-temp-dir {:prefix "formwork-callers-"})]
    (try
      (doseq [[p text] files]
        (fs/create-dirs (fs/parent (fs/path root p)))
        (spit (str (fs/path root p)) text))
      (callers/broken (merge {:path "src/app/a.clj" :before before :after after
                              :vars (or (changed before after) {"app.a" #{"f"}})
                              :files (sort (keys files)) :text-of files :start-of files
                              :project {:root (str root)}}
                             opts))
      (finally (fs/delete-tree root)))))

(defn- messages [broken] (into {} (for [{:keys [path findings]} broken] [path (mapv :message findings)])))

(deftest broken-test
  (let [a1 "(ns app.a)\n(defn f [x] x)\n"
        a2 "(ns app.a)\n(defn f [x y] [x y])\n"
        b "(ns app.b (:require [app.a :as a]))\n(defn g [] (a/f 1))\n"]
    (testing "a caller with the old number of arguments"
      (is (= {"src/app/b.clj" ["app.a/f is called with 1 arg but expects 2"]}
             (messages (broken a1 a2 {"src/app/b.clj" b})))))
    (testing "a caller written before the function, or before its file"
      (is (= {"src/app/b.clj" ["app.a/f is called with 1 arg but expects 2"]}
             (messages (broken "(ns app.a)\n" a2 {"src/app/b.clj" b}))
             (messages (broken "" a2 {"src/app/b.clj" b}))))
      (is (nil? (broken "" a1 {"src/app/b.clj" b}))))
    (testing "a namespace required through a prefix list"
      (is (= ["src/app/b.clj" "src/app/c.clj"]
             (map :path (broken a1 a2 {"src/app/b.clj" "(ns app.b (:require (app [z :as z] [a :as a])))\n(defn g [] (z/q (a/f 1)))\n"
                                       "src/app/c.clj" "(ns app.c (:require [app [a :refer [f]]]))\n(defn g [] (f 1))\n"})))))
    (testing "a project whose clj-kondo configuration asks for absolute paths"
      (is (= ["src/app/b.clj"]
             (map :path (broken a1 a2 {"src/app/b.clj" b
                                       ".clj-kondo/config.edn" "{:output {:canonical-paths true}}"})))))
    (testing "only what the change caused"
      (is (nil? (broken a1 a2 {"src/app/b.clj" "(ns app.b (:require [app.a :as a]))\n(defn g [] (a/f 1 2))\n"})) "a caller that is right now")
      (is (nil? (broken a1 a2 {"src/app/b.clj" "(ns app.b (:require [app.a :as a]))\n(defn g [f] (f) (nope) (a/h))\n"})) "problems from before")
      (is (nil? (broken a1 a2 {"src/app/b.clj" "(ns app.b (:require [app.a :as a]))\n(defn g [] #_:clj-kondo/ignore (a/f 1))\n"})) "ignored by the project")
      (is (nil? (broken a1 a2 {"src/app/b.clj" "(ns app.b)\n(defn f [x] x)\n(f 1)\n"})) "a var of the same name elsewhere"))
    (testing "what the session's start had is not new"
      (is (nil? (broken a1 a2 {"src/app/b.clj" b} {:start a2})))
      (is (some? (broken a1 a2 {"src/app/b.clj" b} {:start a2 :start-of {"src/app/b.clj" "(ns app.b (:require [app.a :as a]))\n(defn g [] (a/f 1 2))\n"}}))
          "the caller was changed to the new arity and is wrong again")
      (is (some? (broken a1 a2 {"src/app/b.clj" b} {:start a2 :start-of {}})) "a caller made in the session"))
    (testing "the kinds of findings the project wants"
      (is (nil? (broken a1 a2 {"src/app/b.clj" b} {:report #{:style}}))))))

(deftest note-test
  (let [f (fn [r] {:row r :col 2 :level "error" :type "invalid-arity" :message "app.a/f is called with 1 arg but expects 2"})]
    (is (nil? (callers/note "src/app/a.clj" nil)))
    (is (= (str "clj-kondo found 1 new problem in other files, caused by the change to src/app/a.clj:\n"
                "  src/app/b.clj:3:2 error: app.a/f is called with 1 arg but expects 2")
           (callers/note "src/app/a.clj" [{:path "src/app/b.clj" :findings [(f 3)]}])))
    (testing "a long list is cut, with what is left counted"
      (let [n (callers/note "src/app/a.clj" [{:path "src/app/b.clj" :findings (map f (range 1 12))}
                                             {:path "src/app/c.clj" :findings (map f (range 1 5))}])]
        (is (str/includes? n "15 new problems"))
        (is (str/ends-with? n "… and 3 more in 1 file"))
        (is (= 14 (count (str/split-lines n))))))))
