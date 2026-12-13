(ns formwork.package-test
  "The distribution files agree with each other: one version and one description everywhere,
   and every path a harness is told about exists."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [formwork.cli :as cli]))

(defn- read-json [f] (json/parse-string (slurp f) true))

(deftest one-version
  (let [pkg (read-json "package.json")
        plugin (read-json ".claude-plugin/plugin.json")]
    (is (re-matches #"\d+\.\d+\.\d+" cli/version))
    (testing "the Pi package, the Claude Code plugin and formwork report the same version"
      (is (= cli/version (:version pkg)))
      (is (= cli/version (:version plugin))))
    (testing "formwork-report has no version of its own: it is the release's"
      (is (= cli/version @(requiring-resolve 'formwork.report/version))))))

(deftest one-description
  (testing "the README's first paragraph is the description in every manifest (RELEASING.md)"
    (let [readme (-> (slurp "README.md") (str/split #"\n\n") second (str/replace #"\s+" " ") str/trim)
          market (read-json ".claude-plugin/marketplace.json")]
      (is (str/starts-with? readme "Formwork is "))
      (doseq [d [(:description (read-json "package.json"))
                 (:description (read-json ".claude-plugin/plugin.json"))
                 (:description market)
                 (-> market :plugins first :description)]]
        (is (str/starts-with? d readme) d)))))

(deftest paths-exist
  (testing "the Pi extension named in package.json"
    (doseq [ext (get-in (read-json "package.json") [:pi :extensions])]
      (is (fs/regular-file? ext) ext)))
  (testing "the plugin's hooks and the command they run"
    (let [plugin (read-json ".claude-plugin/plugin.json")
          hooks (read-json (:hooks plugin))
          commands (for [[_ entries] (:hooks hooks), e entries, h (:hooks e)] (:command h))]
      (is (seq commands))
      (doseq [c commands]
        (let [[_ path] (re-find #"\$\{CLAUDE_PLUGIN_ROOT\}/(\S+?)\"" c)]
          (is (fs/executable? path) c)))))
  (testing "the marketplace lists this plugin under its own name"
    (is (= (:name (read-json ".claude-plugin/plugin.json"))
           (-> (read-json ".claude-plugin/marketplace.json") :plugins first :name)))))

(deftest launcher-is-plain-sh
  (testing "bin/formwork runs under any POSIX sh (macOS, Git Bash, Alpine): no bashisms, no `readlink -f`"
    (let [text (slurp "bin/formwork")]
      (is (str/starts-with? text "#!/bin/sh"))
      (is (not (str/includes? text "readlink -f")))
      (is (not (str/includes? text "BASH_SOURCE"))))))

(deftest plugin-commands
  (testing "every /formwork:<command> runs a formwork command the user typed, never on the model's initiative"
    (doseq [f (fs/glob "commands" "*.md")
            :let [text (slurp (str f))
                  sub (str/replace (str (fs/file-name f)) #"\.md$" "")]]
      (is (str/includes? text "disable-model-invocation: true") (str f))
      (is (str/includes? text (str "!`\"${CLAUDE_PLUGIN_ROOT}/bin/formwork\" " sub "`")) (str f))
      (is (contains? (set (keys cli/commands)) sub) (str sub " is a formwork command")))))
