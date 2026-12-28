(ns formwork.files-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [formwork.cli]
            [formwork.files :as files]))

(deftest the-size-limit
  (let [root (fs/create-temp-dir {:prefix "formwork-files-"})]
    (try
      (doseq [[rel n] [["src/a.clj" 99] ["src/b.clj" 100] ["src/c.cljc" 250] ["README.md" 500]]]
        (fs/create-dirs (fs/parent (fs/path root rel)))
        (spit (str (fs/path root rel)) (apply str (repeat n "x"))))
      (is (= ["src/a.clj"] (keys (files/scan root 100))) "followed: smaller than the limit")
      (is (= [["src/c.cljc" 250] ["src/b.clj" 100]] (files/oversized root 100))
          "not followed: the limit and above, largest first; other files are neither")
      (is (= 3 (count (files/scan root 1000))))
      (finally (fs/delete-tree root)))))

(deftest sizes-for-people
  (is (= ["4 MB" "5.1 MB" "1.7 MB" "640 KB" "1 KB"]
         (map files/describe-size [4000000 5088921 1680000 640123 12]))))

(deftest what-to-do-about-large-files
  (let [advice #'formwork.cli/large-files-advice]
    (is (str/starts-with? (advice [["a.clj" 4400000]]) "Split it into smaller files, or raise the limit and accept slower checks"))
    (is (str/includes? (advice [["a.clj" 4400000]]) "{:files {:max-mb 5}} in .formwork.edn or "))
    (is (str/includes? (advice [["a.clj" 5000000] ["b.clj" 4100000]]) "Split them into smaller files")
        "several")
    (is (str/includes? (advice [["a.clj" 5000000]]) "{:files {:max-mb 6}}") "above the largest, which the limit excludes")
    (is (= "Split it into smaller files: above 30 MB a check may take longer than a hook may run."
           (advice [["dump.edn" 31000000]])))))
