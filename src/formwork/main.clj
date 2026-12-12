(ns formwork.main
  "Entry point. Answers what needs no project work — the version, and hook events that
   cannot concern Clojure code — before loading the rest of formwork, so that a hook installed
   for every project costs little where there is nothing to do."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [formwork.discovery :as discovery]
            [formwork.files :as files]
            [formwork.state :as state]))

(defn- monorepo-session?
  "Is `cwd`, which is not inside a project, a monorepo root formwork works for? At session
   start when there are projects below it; afterwards when a session start marked it as one."
  [{:keys [cwd hook_event_name]}]
  (if (= "SessionStart" hook_event_name)
    (some? (discovery/modules-below cwd))
    (fs/exists? (state/file (str (fs/canonicalize (or cwd "."))) "monorepo.edn")))) ; formwork.project/monorepo-file

(defn- nothing-to-do?
  "Is a hook event certain to need nothing from formwork? Outside a Clojure project (unless a
   Clojure file was edited, or it is a monorepo root with projects below it), and after an edit
   tool changed a file that is not Clojure."
  [{:keys [cwd tool_input tool_name] :as event}]
  (let [file (when-not (str/starts-with? (str tool_name) "mcp__") ; an MCP tool is a command (formwork.cli/hook)
               (some #(when (string? %) %) [(:file_path tool_input) (:path tool_input) (:filePath tool_input)]))
        command (:command tool_input)]
    (or (and (nil? (discovery/module-root (or cwd ".")))
             (not (and file (files/clojure-file? file)))
             (not (monorepo-session? event)))
        (and file (not (files/clojure-file? file)) (not (string? command))))))

(defn -main [& args]
  (let [[cmd] args]
    (cond
      (#{"version" "--version" "-V"} cmd)
      (println (str "formwork " (str/trim (slurp (io/resource "formwork/VERSION")))))

      (= "hook" cmd)
      (let [input (slurp *in*)
            event (try (json/parse-string input true) (catch Exception _ nil))]
        (if (and event (nothing-to-do? event))
          (System/exit 0)
          (binding [*in* (java.io.BufferedReader. (java.io.StringReader. input))]
            (apply (requiring-resolve 'formwork.cli/-main) args))))

      :else
      (apply (requiring-resolve 'formwork.cli/-main) args))))
