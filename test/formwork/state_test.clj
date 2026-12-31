(ns formwork.state-test
  "The checkout location formwork finds for itself: installation-dir and its file: URL parsing."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.state :as state]))

(deftest file-urls-decode-to-paths
  (testing "file:/, file:/// and raw spaces"
    (is (= (str (fs/path "/tmp/fw space é"))
           (str (state/file-url->path "file:/tmp/fw%20space%20%c3%a9"))))
    (is (= (str (fs/path "/tmp/fw space"))
           (str (state/file-url->path "file:///tmp/fw%20space"))))
    (is (= (str (fs/path "/tmp/fw space"))
           (str (state/file-url->path "file:/tmp/fw space")))))
  (testing "a plus is a plus, not a space"
    (is (= (str (fs/path "/tmp/a+b"))
           (str (state/file-url->path "file:/tmp/a+b")))))
  (testing "Windows drive paths drop the slash before the drive"
    (is (= "C:/Users/fw space" (str (state/file-url->path "file:/C:/Users/fw%20space" true)))))
  (testing "not a file URL"
    (is (nil? (state/file-url->path "jar:file:/tmp/x.jar!/formwork/VERSION")))
    (is (nil? (state/file-url->path "http://example.invalid/formwork/VERSION")))))

(deftest installation-dir-from-an-encoded-resource-url
  (let [dir (fs/create-temp-dir {:prefix "formwork checkout é-"})
        version (fs/path dir "resources" "formwork" "VERSION")]
    (try
      (fs/create-dirs (fs/parent version))
      (spit (str version) "0.9.0\n")
      (let [url (str (java.net.URI. "file" nil (str version) nil))
            expected (str (fs/canonicalize dir))]
        (testing "the URL is percent-encoded for the space"
          (is (str/includes? url "%20")))
        (testing "the checkout root is the decoded, canonical directory"
          (is (= expected (str (state/checkout-dir-from-resource-url url)))))
        (testing "lowercase percent escapes (as Jolt's resource URL writes them) decode too"
          (let [lower (str "file:"
                           (-> (str version)
                               (str/replace " " "%20")
                               (str/replace "é" "%c3%a9")))]
            (is (str/includes? lower "%c3%a9"))
            (is (= expected (str (state/checkout-dir-from-resource-url lower))))))
        (testing "a URL that is not the checkout's VERSION resource names no checkout"
          (is (nil? (state/checkout-dir-from-resource-url "file:/tmp/x/resources/formwork/OTHER")))
          (is (nil? (state/checkout-dir-from-resource-url "jar:file:/tmp/x.jar!/formwork/VERSION")))))
      (finally (fs/delete-tree dir)))))

(deftest installation-dir-points-at-this-checkout
  (let [dir (state/installation-dir)]
    (is (some? dir))
    (is (fs/regular-file? (fs/path dir "resources" "formwork" "VERSION")))))
