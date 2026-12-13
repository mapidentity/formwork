;; A stand-in for a project's own file watcher, for the tests: it polls src/ every 100 ms and
;; loads each changed .clj file through formwork.report/load!, as the watchers of conj-2026 and
;; parens-to-production do with three added calls. Run in the project directory:
;;
;;   bb -cp src:<formwork>/report/src <formwork>/test/loop/watcher.clj
(require '[clojure.java.io :as io]
         '[formwork.report :as report])

(defn- stamps []
  (into {} (for [^java.io.File f (file-seq (io/file "src"))
                 :when (and (.isFile f) (.endsWith (.getName f) ".clj"))]
             [(.getPath f) (.lastModified f)])))

(report/watching! {:loader "test.watcher" :paths ["src"]})

(loop [seen (stamps)]
  (Thread/sleep 100)
  (let [now (stamps)
        changed (sort (for [[p t] now :when (not= t (get seen p))] p))]
    (when (seq changed)
      (report/batch
       (fn []
         (doseq [p changed]
           (try (report/load! p #(load-file p))
                (println "reloaded" p)
                (catch Throwable e
                  (println "reload FAILED" p "—" (ex-message e))))))))
    (recur now)))
