(ns formwork.repl
  "Rendering of the project REPL's answers (resources/formwork/repl_server.clj and
   bb_repl_server.clj; the daemon itself is started and reached by formwork.project)."
  (:require [clojure.string :as str]))

(def marker
  "The servers' first argument (kept for the argument positions; the socket protocol does not
   use it)."
  "::formwork ")

;; ------------------------------------------------------------------ result formatting

(defn format-refresh [{:keys [reloaded errors]}]
  (str/join "\n"
            (concat
             (when (seq reloaded)
               [(str ";; reloaded " (str/join ", " (take 8 reloaded))
                     (when (> (count reloaded) 8) (str " and " (- (count reloaded) 8) " more")))])
             (for [{:keys [ns message]} errors]
               (str ";; RELOAD FAILED for " ns " — it is not loaded until this is fixed:\n"
                    (str/join "\n" (map #(str ";;   " %) (str/split-lines (str message)))))))))

(defn format-error [{:keys [message data frames]}]
  (str/join "\n" (concat [(str message)]
                         (when data [(str "ex-data: " data)])
                         (map #(str "  at " %) frames))))

(defn format-eval
  "Renders an :eval response the way a REPL transcript reads."
  [{:keys [results out refresh]} async]
  (let [parts (concat
               (let [r (format-refresh refresh)] (when (seq r) [r]))
               (when (seq async) [(str/join "\n" (take-last 20 async))])
               (when (seq (str/trim (str out))) [(str/trimr out)])
               (for [r results]
                 (if (:error r)
                   (format-error (:error r))
                   (str "=> " (:value r)))))]
    (if (seq parts) (str/join "\n" parts) "(no forms evaluated)")))
