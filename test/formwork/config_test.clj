(ns formwork.config-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [formwork.config :as config]))

(defn- with-user-config
  "Calls f with `m` as the user's configuration."
  [m f]
  (with-redefs-fn {#'config/read-user-config (constantly m)} f))

(deftest trust-setting-from-the-user-configuration
  ;; FORMWORK_TRUST, when the environment running the tests has it, replaces the configuration
  (when-not (System/getenv "FORMWORK_TRUST")
    (let [home (System/getProperty "user.home")
          setting #(with-user-config {:trust {:projects %}} config/trust-setting)]
      (testing "absolute folders, ~ for the home directory; anything else is ignored and named"
        (is (= {:folders [(str (fs/path home "src")) home "/abs"] :ignored ["rel" "./x"]}
               (select-keys (setting ["~/src" "~" "/abs" "rel" "./x" ""]) [:folders :ignored]))))
      (testing "the forms it may take"
        (is (= :all (:folders (setting :all))))
        (is (= :all (:folders (setting "all"))))
        (is (= ["/one"] (:folders (setting "/one"))) "one folder as a string")
        (is (= ["/a" "/b"] (sort (:folders (setting #{"/a" "/b"}))))))
      (testing "where it came from"
        (is (= :user (:source (setting ["/a"]))))
        (is (= (config/user-config-file) (:file (setting ["/a"])))))
      (testing "no :trust, no setting"
        (is (nil? (with-user-config {:verify {:auto :batch}} config/trust-setting)))
        (is (nil? (with-user-config nil config/trust-setting)))))))

(deftest trust-of-a-project-file
  (when-not (System/getenv "FORMWORK_TRUST")
    (let [root (str (fs/canonicalize (fs/create-temp-dir)))
          file (fs/path root "work" "app" ".formwork.edn")]
      (try
        (fs/create-dirs (fs/parent file))
        (spit (str file) "{:verify {:auto :batch}}\n")
        (with-user-config {:trust {:projects [(str root "/work")]}}
          #(is (= {:by :folder :folder (str root "/work") :source :user :file (config/user-config-file)}
                  (config/trust-of file))))
        (with-user-config {:trust {:projects [(str root "/wor") (str root "/other")]}}
          #(is (nil? (config/trust-of file)) "by path component, not by prefix"))
        (with-user-config {:trust {:projects :all}}
          #(is (= :all (:folder (config/trust-of file)))))
        (with-user-config {:trust {:projects :all}}
          #(is (nil? (config/trust-of (fs/path root "missing.edn"))) "only a file that exists"))
        (is (= "`formwork trust`" (config/describe-trust {:by :command})))
        (is (= "FORMWORK_TRUST, folder /w" (config/describe-trust {:by :folder :folder "/w" :source :invocation :variable "FORMWORK_TRUST"})))
        (is (= ":trust in /c.edn, all projects" (config/describe-trust {:by :folder :folder :all :source :user :file "/c.edn"})))
        (finally (fs/delete-tree root))))))

(deftest the-file-size-limit
  (when-not (System/getenv "FORMWORK_FILES_MAX_MB")
    (let [limit (fn [project-config & [user-config]]
                  (with-user-config user-config
                    #(get (config/resolve-config {:formwork-config {:config project-config :file "/p/.formwork.edn"}} {})
                          :files/max-mb)))]
      (is (= {:value 4 :source :default} (limit nil)))
      (is (= {:value 8 :source :formwork :file "/p/.formwork.edn"} (limit {:files {:max-mb 8}})))
      (is (= 0.5 (:value (limit {:files {:max-mb 0.5}}))) "fractions of a MB")
      (is (= {:value 6 :source :user :file (config/user-config-file)} (limit nil {:files {:max-mb 6}})))
      (is (= 8 (:value (limit {:files {:max-mb 8}} {:files {:max-mb 6}}))) "the project's file wins over the user's")
      (doseq [bad [0 -1 "big" :large nil ##Inf]]
        (is (= 4 (:value (limit {:files {:max-mb bad}}))) (str "ignored: " (pr-str bad)))))))
