;; Builds formwork-report's jar and pom for Clojars, reproducibly, and checks them. Nothing here
;; publishes anything (report/PUBLISHING.md says how, and who decides).
;;
;;   bb report:jar          report/target/formwork-report-VERSION.jar and .pom, with SHA-256
;;   bb report:check-jar    builds twice (same bytes?), then loads the jar as a Maven dependency
;;                          on the JVM and in Babashka and runs the library's tests against it
;;
;; Reproducible: entries in a fixed order, every timestamp the last commit that touched report/
;; (or SOURCE_DATE_EPOCH), no build-machine details in the manifest.
(ns build
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util.zip CRC32 ZipEntry ZipOutputStream]))

(def group "io.github.mapidentity")
(def artifact "formwork-report")
(def here (str (fs/canonicalize (fs/parent *file*))))
(def repo (str (fs/parent here)))
(def target (str (fs/path here "target")))

(defn version
  "The library's own `version`, the one source of the number."
  []
  (second (re-find #"\(def version \"([^\"]+)\"\)" (slurp (str (fs/path here "src" "formwork" "report.clj"))))))

(defn- epoch-ms []
  (* 1000 (or (some-> (System/getenv "SOURCE_DATE_EPOCH") not-empty parse-long)
              (some-> (:out (p/sh {:dir repo} "git" "log" "-1" "--format=%ct" "--" "report")) str/trim not-empty parse-long)
              0)))

(defn pom [v]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<project xmlns=\"http://maven.apache.org/POM/4.0.0\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd\">
  <modelVersion>4.0.0</modelVersion>
  <groupId>" group "</groupId>
  <artifactId>" artifact "</artifactId>
  <version>" v "</version>
  <packaging>jar</packaging>
  <name>" artifact "</name>
  <description>Lets a Clojure project's own development tools tell an AI coding agent what they observed: which version of a file the loader loaded or failed to load, a place the developer points at, a value the developer shares. For development only; no dependencies; JVM and Babashka.</description>
  <url>https://github.com/mapidentity/formwork/tree/main/report</url>
  <licenses>
    <license>
      <name>MIT License</name>
      <url>https://opensource.org/licenses/MIT</url>
    </license>
  </licenses>
  <scm>
    <url>https://github.com/mapidentity/formwork</url>
    <connection>scm:git:https://github.com/mapidentity/formwork.git</connection>
    <developerConnection>scm:git:ssh://git@github.com/mapidentity/formwork.git</developerConnection>
    <tag>report-v" v "</tag>
  </scm>
  <dependencies/>
</project>
"))

(defn- sha256 [path]
  (let [d (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest d (fs/read-all-bytes path))))))

(defn jar!
  "Writes target/ARTIFACT-VERSION.jar and .pom; returns their paths and hashes."
  []
  (let [v (version)
        t (epoch-ms)
        pom-text (pom v)
        jar (str (fs/path target (str artifact "-" v ".jar")))
        pom-file (str (fs/path target (str artifact "-" v ".pom")))
        entries [["META-INF/MANIFEST.MF" (.getBytes "Manifest-Version: 1.0\r\nCreated-By: formwork report/build.clj\r\n\r\n" "UTF-8")]
                 ["META-INF/LICENSE" (fs/read-all-bytes (fs/path repo "LICENSE"))]
                 [(str "META-INF/maven/" group "/" artifact "/pom.properties")
                  (.getBytes (str "groupId=" group "\nartifactId=" artifact "\nversion=" v "\n") "UTF-8")]
                 [(str "META-INF/maven/" group "/" artifact "/pom.xml") (.getBytes ^String pom-text "UTF-8")]
                 ["formwork/report.clj" (fs/read-all-bytes (fs/path here "src" "formwork" "report.clj"))]]]
    (fs/create-dirs target)
    (with-open [z (ZipOutputStream. (java.io.FileOutputStream. jar))]
      (doseq [d ["META-INF/" "META-INF/maven/" (str "META-INF/maven/" group "/")
                 (str "META-INF/maven/" group "/" artifact "/") "formwork/"]]
        (.putNextEntry z (doto (ZipEntry. ^String d) (.setTime t)))
        (.closeEntry z))
      (doseq [[name ^bytes bs] entries]
        (let [crc (doto (CRC32.) (.update bs))]
          (.putNextEntry z (doto (ZipEntry. ^String name) (.setTime t) (.setSize (alength bs)) (.setCrc (.getValue crc))))
          (.write z bs)
          (.closeEntry z))))
    (spit pom-file pom-text)
    {:version v :jar jar :pom pom-file :jar-sha256 (sha256 jar) :pom-sha256 (sha256 pom-file)}))

(defn- sh! [opts & args]
  (let [r (apply p/sh (merge {:out :string :err :string} opts) args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "failed: " (str/join " " args) "\n" (:out r) (:err r)) {})))
    (:out r)))

(defn check!
  "Builds twice and compares; then uses the jar as a Maven artifact from a file repository."
  []
  (let [a (jar!) b (jar!)
        repo-dir (str (fs/create-temp-dir {:prefix "formwork-report-repo-"}))
        dir (fs/path repo-dir (str/replace group "." "/") artifact (:version a))
        tests (str (fs/path here "test"))
        run-tests "(require 'formwork.report-test 'formwork.stale-test) (let [r (clojure.test/run-tests 'formwork.report-test 'formwork.stale-test)] (System/exit (if (pos? (+ (:fail r) (:error r))) 1 0)))"]
    (println "jar " (:jar a) (:jar-sha256 a))
    (println "pom " (:pom a) (:pom-sha256 a))
    (when-not (= (select-keys a [:jar-sha256 :pom-sha256]) (select-keys b [:jar-sha256 :pom-sha256]))
      (throw (ex-info "two builds differ" {:a a :b b})))
    (println "reproducible: two builds, identical bytes")
    (fs/create-dirs dir)
    (fs/copy (:jar a) (fs/path dir (str artifact "-" (:version a) ".jar")))
    (fs/copy (:pom a) (fs/path dir (str artifact "-" (:version a) ".pom")))
    (let [contents (sh! {} "unzip" "-Z1" (:jar a))]
      (println "contents:" (str/join ", " (remove #(str/ends-with? % "/") (str/split-lines contents)))))
    (println "== Babashka, the jar on the classpath, the library's tests")
    (println (str/trim (sh! {:dir here} "bb" "-cp" (str (:jar a) ":" tests) "-e" run-tests)))
    (if (fs/which "clojure")
      (let [deps (pr-str {:paths [tests]
                          :deps {(symbol group artifact) {:mvn/version (:version a)}
                                 'org.clojure/clojure {:mvn/version "1.12.4"}}
                          :mvn/repos {"formwork-report-check" {:url (str "file://" repo-dir)}}})]
        (println "== JVM, resolved as a Maven dependency, the library's tests")
        (println (str/trim (sh! {:dir (str (fs/create-temp-dir))} "clojure" "-Sdeps" deps "-Spath")))
        (println (str/trim (sh! {:dir (str (fs/create-temp-dir))} "clojure" "-Sdeps" deps "-M" "-e" run-tests))))
      (println "== JVM: skipped (no Clojure CLI on the PATH)"))
    (fs/delete-tree repo-dir)
    a))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "check" (check!)
    (let [r (jar!)]
      (println "jar " (:jar r) (:jar-sha256 r))
      (println "pom " (:pom r) (:pom-sha256 r)))))
