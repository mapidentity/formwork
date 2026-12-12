(ns formwork.test-runner
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]))

(defn- test-nses []
  (->> (fs/glob "test" "**/*_test.clj")
       (map #(-> (str/join "." (map str (fs/components (fs/relativize "test" %))))
                 (str/replace #"\.clj$" "")
                 (str/replace "_" "-")
                 symbol))
       sort))

(defn- run-nses [nses]
  (apply require nses)
  (let [{:keys [fail error]} (apply t/run-tests nses)]
    (when (pos? (+ fail error)) (System/exit 1))))

(def ^:private end-to-end
  "Namespaces with real projects and the real launcher (slower): `bb test:integration`."
  '#{formwork.integration-test formwork.reliability-test})

(defn run
  "Unit tests (everything but the end-to-end tests)."
  [_]
  (run-nses (remove end-to-end (remove #{'formwork.support} (test-nses)))))

(defn integration
  "End-to-end tests."
  [_]
  (run-nses (sort end-to-end)))
