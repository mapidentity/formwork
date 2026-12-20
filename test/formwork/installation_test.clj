(ns formwork.installation-test
  "Which installation of the project's formatter formats its code (formwork.format/installation),
   and formatting through a formatter program. The programs here are stand-ins: shell scripts
   that write down how they were called and change only the layout of what they read."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.cli :as cli]
            [formwork.discovery :as discovery]
            [formwork.format :as fmt]
            [formwork.state]
            [formwork.support :as support]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "formwork-inst-"})))

(defn- write! [dir rel text]
  (let [f (fs/path dir rel)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) text)
    (str f)))

(defn- zprint-in [dir & [opts]]
  (support/formatter-stand-in! dir "zprint" (merge {:version-flag "-v" :version-line "zprint-9.9.1" :version-err? true :indent 3} opts)))

(defn- cljfmt-in [dir & [opts]]
  (support/formatter-stand-in! dir "cljfmt" (merge {:version-flag "--version" :version-line "cljfmt 9.8.7" :indent 4} opts)))

(def ^:private messy "(defn   scale [xs   k]\n(map (fn [x]\n(* x k))   xs))")

;; ------------------------------------------------------------------ which installation

(deftest the-order-of-installations
  (let [declared [{:deps '{zprint/zprint {:mvn/version "1.2.9"}} :version "1.2.9" :source "deps.edn alias :fmt"}]
        on-path (fn [exe] ({"zprint" "/usr/local/bin/zprint" "myzp" "/opt/myzp"} exe))]
    (testing "1. a configured program comes first"
      (let [i (fmt/installation :zprint {:configured {:command ["myzp" "--fast"] :source ".formwork.edn"}
                                         :declared declared :which on-path})]
        (is (= [:executable :configured "/opt/myzp" ["myzp" "--fast"]] ((juxt :kind :origin :path :command) i)))))
    (testing "a configured program that is not there is not replaced by another installation"
      (let [i (fmt/installation :zprint {:configured {:command ["gone"] :source ".formwork.edn"} :which on-path})]
        (is (= :executable (:kind i)))
        (is (= "`gone` (.formwork.edn) was not found." (:missing i)))
        (is (= {:error "`gone` (.formwork.edn) was not found."} (fmt/available? i)))))
    (testing "a configured path is taken relative to the module"
      (let [dir (temp-dir)
            exe (zprint-in (str (fs/path dir "bin")))]
        (is (= (str (fs/absolutize exe))
               (:path (fmt/installation :zprint {:configured {:command ["bin/zprint"] :source "x"} :root dir}))))))
    (testing "2. a version the project declares comes before a program on the PATH"
      (let [i (fmt/installation :zprint {:declared declared :which on-path})]
        (is (= [:library :declared '{zprint/zprint {:mvn/version "1.2.9"}} "deps.edn alias :fmt"]
               ((juxt :kind :origin :deps :source) i)))))
    (testing "3. the formatter's program on the PATH"
      (is (= [:executable :path "/usr/local/bin/zprint"] ((juxt :kind :origin :path) (fmt/installation :zprint {:which on-path})))))
    (testing "4. formwork's own library"
      (is (= (fmt/default-installation :zprint) (fmt/installation :zprint {:which (constantly nil)})))
      (is (= (fmt/default-installation :cljfmt) (fmt/installation :cljfmt {:which on-path}))))
    (testing "programs can be left out (:format {:executable false})"
      (is (= :library (:kind (fmt/installation :zprint {:programs? false :which on-path})))))
    (testing "no formatter"
      (is (= :none (:kind (fmt/installation :none {}))))
      (is (= {:error "Formatting is switched off (:format/formatter :none)."} (fmt/available? (fmt/installation :none {})))))))

(deftest versions-the-project-declares
  (let [dir (temp-dir)]
    (write! dir "deps.edn" (pr-str '{:deps {org.clojure/clojure {:mvn/version "1.12.0"}}
                                     :aliases {:fmt {:extra-deps {zprint/zprint {:mvn/version "1.2.9"}}}
                                               :cljfmt {:deps {dev.weavejester/cljfmt {:mvn/version "0.12.0"}}}
                                               :git {:deps {io.github.weavejester/cljfmt {:git/tag "0.13.0" :git/sha "abc1234"}}}}}))
    (write! dir "bb.edn" (pr-str '{:deps {zprint/zprint {:mvn/version "1.3.0"}}}))
    (write! dir "project.clj" "(defproject demo \"0.1.0\"\n  :dependencies [[zprint \"1.2.9\"]]\n  :profiles {:dev {:dependencies [[cljfmt \"0.9.2\"]]}})\n")
    (let [libs (:formatter-libraries (discovery/inventory dir))]
      (testing "bb.edn first, then deps.edn, then project.clj; one entry per version, where it is first declared"
        (is (= [["1.3.0" "bb.edn :deps"] ["1.2.9" "deps.edn alias :fmt"]] (map (juxt :version :source) (:zprint libs))))
        (is (= '{zprint/zprint {:mvn/version "1.2.9"}} (:deps (second (:zprint libs))))))
      (testing "an unqualified name in project.clj is group and artifact; git coordinates are not versions"
        (is (= [["0.12.0" "deps.edn alias :cljfmt"] ["0.9.2" "project.clj profile :dev"]]
               (map (juxt :version :source) (:cljfmt libs))))
        (is (= '{cljfmt/cljfmt {:mvn/version "0.9.2"}} (:deps (second (:cljfmt libs)))))))
    (testing "the others are kept to be shown"
      (is (= ["1.2.9"] (map :version (:also (fmt/installation :zprint {:declared (:zprint (:formatter-libraries (discovery/inventory dir)))})))))))
  (testing "nothing declared"
    (let [dir (temp-dir)]
      (write! dir "deps.edn" "{:deps {}}\n")
      (is (= {} (:formatter-libraries (discovery/inventory dir)))))))

;; ------------------------------------------------------------------ formatting through a program

(deftest formatting-through-zprint-program
  (let [bin (temp-dir)
        project (temp-dir)
        exe (zprint-in bin)
        inst (fmt/installation :zprint {:which {"zprint" exe}})
        rc (write! project ".zprintrc" "{:width 30 :map {:comma? false}}\n")]
    (testing "the program formats each changed form, with the project's options as a map, away from the project"
      (let [r (fmt/format-text messy {:installation inst :formatter :zprint :root project :formatter-config rc})]
        (is (= "(defn   scale [xs   k]\n   (map (fn [x]\n   (* x k))   xs))" (:text r)))
        (is (= [1] (map :line (:formatted r))))
        (is (= "{:width 30, :map {:comma? false}}\n" (slurp (str (fs/path bin "zprint.args")))))
        (is (not (str/starts-with? (str/trim (slurp (str (fs/path bin "zprint.pwd")))) project))
            "it runs in formwork's own directory, where it finds no project file by itself")))
    (testing "no options file: no options map"
      (fmt/format-text messy {:installation inst :formatter :zprint :root project})
      (is (str/blank? (slurp (str (fs/path bin "zprint.args"))))))
    (testing "options that zprint's command line would evaluate are not passed on"
      (let [code (write! project "code/.zprintrc" "{:width (+ 10 10)}\n")
            _ (spit (str (fs/path bin "zprint.args")) "not called")
            r (fmt/format-text messy {:installation inst :formatter :zprint :root project :formatter-config code})]
        (is (= messy (:text r)))
        (is (str/includes? (:why (first (:skipped r))) "the project's zprint options hold code ((+ 10 10))"))
        (is (= "not called" (slurp (str (fs/path bin "zprint.args")))) "the program was not called")))
    (testing "its version"
      (is (= "9.9.1" (fmt/program-version inst))))
    (testing "the layout it makes, for nesting notes"
      (is (= "(f\n   x)" ((fmt/layout-fn inst {:root project}) "(f\nx)"))))
    (testing "a program that fails: the form is left as it was, with its message"
      (let [failing (zprint-in (temp-dir) {:fail "Failed to zprint: bad input"})
            r (fmt/format-text messy {:installation (fmt/installation :zprint {:which {"zprint" failing}}) :formatter :zprint})]
        (is (= messy (:text r)))
        (is (str/includes? (:why (first (:skipped r))) "exited with 3: Failed to zprint: bad input"))))))

(deftest formatting-through-cljfmt-program
  (let [bin (temp-dir)
        exe (cljfmt-in bin)
        inst (fmt/installation :cljfmt {:which {"cljfmt" exe}})
        args #(str/split-lines (slurp (str (fs/path bin "cljfmt.args"))))]
    (testing "`fix -`; an .edn configuration file is passed as it is; stderr is not part of the form"
      (let [project (temp-dir)
            edn (write! project ".cljfmt.edn" "{:indents {foo [[:inner 0]]}}\n")
            r (fmt/format-text messy {:installation inst :formatter :cljfmt :root project :formatter-config edn})]
        (is (= "(defn   scale [xs   k]\n    (map (fn [x]\n    (* x k))   xs))" (:text r)))
        (is (= ["fix" "--config" edn "-"] (args)))))
    (testing "a .clj configuration file is never passed: formwork's copy of its data, read without evaluation"
      (let [project (temp-dir)
            clj (write! project ".cljfmt.clj" "{:indents {#\"^def\" [[:inner 0]] foo [[:block 1]]}}\n")]
        (fmt/format-text messy {:installation inst :formatter :cljfmt :root project :formatter-config clj})
        (let [[_ flag copy] (args)]
          (is (= "--config" flag))
          (is (not= clj copy))
          (is (not (str/starts-with? copy project)))
          (is (str/ends-with? copy ".clj"))
          (is (= "{:indents {#\"^def\" [[:inner 0]], foo [[:block 1]]}}" (slurp (str (fs/path bin "cljfmt.config"))))))))
    (testing "a .clj file that would run code is refused, and the program is not called"
      (let [project (temp-dir)
            clj (write! project ".cljfmt.clj" "#=(java.lang.System/exit 7)\n")
            _ (spit (str (fs/path bin "cljfmt.args")) "not called")
            r (fmt/format-text messy {:installation inst :formatter :cljfmt :root project :formatter-config clj})]
        (is (= messy (:text r)))
        (is (str/starts-with? (:why (first (:skipped r))) "formatter error"))
        (is (= ["not called"] (args)))))
    (testing "no configuration file"
      (fmt/format-text messy {:installation inst :formatter :cljfmt :root (temp-dir)})
      (is (= ["fix" "-"] (args))))
    (testing "its version"
      (is (= "9.8.7" (fmt/program-version inst))))))

(deftest describing-installations
  (is (= "the zprint on the PATH: /usr/bin/zprint"
         (fmt/describe-installation (fmt/installation :zprint {:which {"zprint" "/usr/bin/zprint"}}))))
  (is (= "`myzp --fast` (.formwork.edn): /opt/myzp"
         (fmt/describe-installation (fmt/installation :zprint {:configured {:command ["myzp" "--fast"] :source ".formwork.edn"}
                                                               :which {"myzp" "/opt/myzp"}}))))
  (is (= "zprint/zprint 1.2.9, declared in deps.edn alias :fmt, as a library in formwork"
         (fmt/describe-installation (fmt/installation :zprint {:declared [{:deps '{zprint/zprint {:mvn/version "1.2.9"}} :source "deps.edn alias :fmt"}]}))))
  (is (= "zprint/zprint 1.3.0, formwork's own, as a library (the project declares no version and no zprint is on the PATH)"
         (fmt/describe-installation (fmt/installation :zprint {:which (constantly nil)})))))

(deftest a-declared-version-needs-setup
  (let [state (temp-dir)
        jar (write! (temp-dir) "zprint-0.0.2-test.jar" "the jar formwork setup saw")
        deps '{zprint/zprint {:mvn/version "0.0.2-test"}}
        inst (fmt/installation :zprint {:declared [{:deps deps :source "deps.edn :deps"}]})]
    (with-redefs-fn {#'formwork.state/base-dir (constantly state)
                     #'fmt/jar-file (constantly (fs/path jar))}
      (fn []
        (testing "in the local Maven repository is not enough: the project chose the version"
          (is (fmt/in-local-repository? inst))
          (is (not (fmt/installed? inst))))
        (testing "formwork setup records the jar it loaded"
          (#'fmt/record-set-up! deps)
          (is (fmt/installed? inst)))
        (testing "a different jar under that version needs setup again"
          (spit jar "another jar")
          (is (not (fmt/installed? inst))))
        (testing "formwork's own version needs no record"
          (is (fmt/installed? (fmt/default-installation :zprint))))))))

(deftest each-module-formats-with-its-own-installation
  ;; One version of a library per process: `formwork format` at a monorepo root must not load
  ;; the root's own installation before a module's declared one.
  (let [root (temp-dir)
        state (temp-dir)
        _ (fs/create-dirs (fs/path root ".git"))
        _ (write! root ".formwork.edn" "{:format {:executable false}}\n")
        _ (write! root "a/deps.edn" "{:paths [\"src\"] :aliases {:fmt {:extra-deps {dev.weavejester/cljfmt {:mvn/version \"0.0.3-test\"}}}}}\n")
        a (write! root "a/src/a/core.clj" "(ns a.core)\n")
        _ (write! root "b/deps.edn" "{:paths [\"src\"]}\n")
        b (write! root "b/src/b/core.clj" "(ns b.core)\n")
        declared [:declared '{dev.weavejester/cljfmt {:mvn/version "0.0.3-test"}}]
        asked (atom [])]
    (with-redefs-fn {#'formwork.state/base-dir (constantly state)
                     #'fmt/available? (fn [inst] (swap! asked conj ((juxt :origin :deps) inst)) {:ok true})
                     #'fmt/format-text (fn [text _] {:text (str text ";\n") :formatted [{:line 1 :end-line 1}] :skipped []})}
      (fn []
        (testing "a module's file: only that module's installation is asked for"
          (let [{:keys [status text]} (cli/format-cmd [a] {:project root})]
            (is (= :ok status))
            (is (= #{declared} (set @asked)))
            (is (str/ends-with? text ", dev.weavejester/cljfmt 0.0.3-test (deps.edn alias :fmt):\na/src/a/core.clj: formatted 1 form (lines 1)"))
            (is (not (str/includes? text " with ")))))
        (testing "two modules: the second one's line names its installation"
          (reset! asked [])
          (let [{:keys [text]} (cli/format-cmd [a b] {:project root})]
            (is (= declared (first @asked)))
            (is (str/includes? text "a/src/a/core.clj: formatted 1 form (lines 1)\n"))
            (is (str/includes? text "b/src/b/core.clj: formatted 1 form (lines 1) with formwork's own library"))))))))
