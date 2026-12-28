(ns formwork.files-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [formwork.files :as files]))

(deftest the-size-limit
  (let [root (fs/create-temp-dir {:prefix "formwork-files-"})]
    (try
      (doseq [[rel n] [["src/a.clj" 99] ["src/b.clj" 100] ["src/c.cljc" 250] ["README.md" 500]]]
        (fs/create-dirs (fs/parent (fs/path root rel)))
        (spit (str (fs/path root rel)) (apply str (repeat n "x"))))
      (with-redefs [files/max-size 100]
        (is (= ["src/a.clj"] (keys (files/scan root))) "followed: smaller than the limit")
        (is (= [["src/c.cljc" 250] ["src/b.clj" 100]] (files/oversized root))
            "not followed: the limit and above, largest first; other files are neither"))
      (finally (fs/delete-tree root)))))

(deftest sizes-for-people
  (is (= ["4 MB" "5.1 MB" "1.7 MB" "640 KB" "1 KB"]
         (map files/describe-size [4000000 5088921 1680000 640123 12]))))
