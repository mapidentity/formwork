(ns formwork.mcp
  "MCP server (stdio transport, newline-delimited JSON-RPC 2.0): formwork's tools for harnesses
   that speak the Model Context Protocol.

     formwork mcp [--project DIR] [--tools eval,test,outline,replace-form,insert-form,check]

   An MCP server cannot see what the harness's own edit tools do, so the automatic checks ride
   on the calls it does see: before every tool call the files changed since the previous call
   are checked (delimiter repair, new diagnostics) and the note is put in front of the result.
   A model that edits with the harness's tools and then evaluates or tests through this server
   therefore still gets the repair and the diagnostics without asking for them. Harnesses with
   hooks should call `formwork after-edit` from the hook instead (see adapters/)."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [formwork.cli :as cli]
            [formwork.project :as project]))

(def protocol-versions #{"2024-11-05" "2025-03-26" "2025-06-18"})
(def server-info {:name "formwork" :version cli/version})

(def instructions
  (str "Clojure tools for this project. Use clj_eval to try out code and check behaviour in the running REPL "
       "(not `clojure -e` in a shell); files you changed are reloaded before each call. "
       "Use clj_test to run tests. Files you changed are checked automatically: when a result starts "
       "with a note about fixed delimiters or new problems, read it before going on."))

(def tool-defs
  {"eval"
   {:name "clj_eval"
    :description "Evaluate Clojure code in the project's running REPL and return what it prints and the value of each form. All project and test namespaces are on the classpath; files you changed are reloaded automatically before each call, and definitions made here persist between calls. Use it to try expressions, call project functions with real data, reproduce a bug, or look things up with (doc f) and (source f). Much faster and safer than `clojure -e` in bash (no shell quoting)."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Clojure code: one or more forms, e.g. (require '[shop.cart :as cart]) (cart/add-item {} \"A1\" 2)"}
                               :ns {:type "string" :description "Namespace to evaluate in (optional, default user). Use a project namespace to call its private functions."}
                               :timeout {:type "integer" :description "Timeout in seconds (optional, default 30)"}}
                  :required ["code"]}
    :call (fn [root {:keys [code ns timeout]}]
            (cli/eval-code [(str code)] (cond-> {:project root}
                                          (not (str/blank? ns)) (assoc :ns ns)
                                          timeout (assoc :timeout (str timeout)))))}

   "test"
   {:name "clj_test"
    :description "Run the project's tests in a fresh process and return a condensed report: the totals plus, for each failing assertion, its location, expected/actual and the relevant stack frames."
    :inputSchema {:type "object"
                  :properties {:target {:type "string" :description "What to run: `all` for every test, a test namespace (e.g. shop.cart-test), or one test var (e.g. shop.cart-test/add-item-test)"}
                               :timeout {:type "integer" :description "Timeout in seconds (optional, default 180)"}}
                  :required ["target"]}
    :call (fn [root {:keys [target timeout]}]
            (cli/run-tests [(str target)] {:project root :timeout (str (or timeout 180))}))}

   "outline"
   {:name "clj_outline"
    :description "Show the structure of Clojure code without reading it all. For a file: its namespace and every top-level form with line range, kind, name, argument lists and first doc line. For a directory: every Clojure file with its namespace and the names it defines."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "File or directory (relative to the project or absolute), e.g. src or src/shop/orders.clj"}}
                  :required ["path"]}
    :call (fn [root {:keys [path]}] (cli/outline [(project/resolve-path root path)] {:project root}))}

   "replace-form"
   {:name "clj_replace_form"
    :description "Replace one top-level form (defn, def, defmethod, deftest, ns, ...) of a Clojure file with new code. The form is addressed by its name, so no old text has to be reproduced; for a defmethod add the dispatch value, e.g. `area :circle`."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "File to change"}
                               :name {:type "string" :description "Name of the top-level form to replace, e.g. place-order"}
                               :code {:type "string" :description "The complete new form (it may be followed by further new forms)"}}
                  :required ["path" "name" "code"]}
    :call (fn [root {:keys [path name code]}]
            (cli/replace-form [(project/resolve-path root path) (str name)] {:project root :code (str code)}))}

   "insert-form"
   {:name "clj_insert_form"
    :description "Insert new top-level code into a Clojure file, before or after an existing top-level form identified by its name. With neither `before` nor `after` the code is appended at the end of the file."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "File to change"}
                               :code {:type "string" :description "The complete new top-level form(s)"}
                               :before {:type "string" :description "Name of the form to insert before (optional)"}
                               :after {:type "string" :description "Name of the form to insert after (optional)"}}
                  :required ["path" "code"]}
    :call (fn [root {:keys [path code before after]}]
            (cli/insert-form [(project/resolve-path root path)]
                             (cond-> {:project root :code (str code)}
                               (not (str/blank? before)) (assoc :before before)
                               (not (str/blank? after)) (assoc :after after))))}

   "attached-eval"
   {:name "clj_attached_eval"
    :description (str "Optional. Evaluates Clojure code in the developer's own running process (their application, with its live "
                      "state), through its nREPL, only as far as the developer authorized it: they attach the process in a terminal "
                      "(`formwork attach`) and admit this session. Without that it says so; there is nothing to work around. Use "
                      "it to look at the running application: what a function returns with the live data, what an atom or "
                      "component holds, why a value differs from what the source suggests. It is not read-only: what your code "
                      "does happens in the developer's process. Its data and state are the developer's: change them only as far as "
                      "the task asks, here, through the application's HTTP interface or in the developer's terminal, and put "
                      "back what you change. Definitions go into your own scratch namespace; var and namespace changes are "
                      "accepted there only. The code must "
                      "read as Clojure: malformed code is refused, not repaired. It never loads code: edit the files, and the "
                      "project's own loader loads them and reports. Do not start, stop or reset the application. Results are "
                      "observations of one process at one moment, not verification. Not clj_eval: clj_eval runs in a separate "
                      "REPL that formwork starts.")
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Clojure code: one or more forms, evaluated one at a time"}
                               :ns {:type "string" :description "Optional: a loaded namespace of the application to evaluate in (to reach private functions). Default: your scratch namespace"}
                               :runtime {:type "string" :description "Optional: the runtime id, when several processes are attached"}
                               :timeout {:type "integer" :description "Optional: seconds, default 30, at most 600"}}
                  :required ["code"]}
    :call (fn [root {:keys [code ns runtime timeout]}]
            ((requiring-resolve 'formwork.attached/run) root code
             ((requiring-resolve 'formwork.attach/identify-session) {:via-env? true})
             {:ns ns :runtime runtime :timeout timeout}))}

   "check"
   {:name "clj_check"
    :description "Check the Clojure files changed since the last call: unbalanced delimiters are fixed when that is safe, and problems the changes introduced are reported. The other tools of this server do this automatically before they run."
    :inputSchema {:type "object" :properties {} :required []}
    :call (fn [_root _args] {:status :ok :text ""})}})

(def default-tools ["eval" "test" "outline" "replace-form" "insert-form" "check"])

(defn- pending-notes
  "Checks what changed since the previous call; returns the note text or nil."
  [root]
  (let [r (try (cli/after-command [] {:project root}) (catch Exception _ nil))]
    (when-not (str/blank? (:text r))
      ;; here the check runs before the tool does, so there is nothing to run again
      (str/replace (:text r) "\n(The command ran before this fix; run it again if it loaded that file.)" ""))))

(defn- call-tool [root tools {:keys [name arguments]}]
  (if-let [tool (first (filter #(= name (:name %)) tools))]
    (let [missing (remove #(contains? arguments (keyword %)) (get-in tool [:inputSchema :required]))]
      (if (seq missing)
        {:content [{:type "text" :text (str "Missing required parameter: " (str/join ", " missing))}] :isError true}
        (let [notes (pending-notes root)
              r (try ((:call tool) root arguments)
                     (catch Exception e {:status :error :text (str name " failed: " (ex-message e))})
                     ;; deeply nested input can exhaust a reader's stack; the server stays up
                     (catch StackOverflowError _ {:status :error :text (str name " failed: the input is nested too deeply to process")}))
              ;; an edit made by this call is checked by the command itself; nothing is pending after it
              _ (when (#{"clj_replace_form" "clj_insert_form"} name) (project/changes! root))
              body (-> (str/join "\n\n" (remove str/blank? [notes (:text r)]))
                       (str/replace (str root "/") ""))]          ; paths as the model wrote them
          {:content [{:type "text" :text (if (str/blank? body)
                                           (if (= "clj_check" name) "No changed Clojure file has problems." "(no output)")
                                           body)}]
           :isError (boolean (#{:failed :error :unreadable} (:status r)))})))
    {:content [{:type "text" :text (str "Unknown tool: " name)}] :isError true}))

(defn- handle
  "Returns the response map for a request, or nil for a notification."
  [root tools {:keys [id method params]}]
  (let [result (fn [r] {:jsonrpc "2.0" :id id :result r})]
    (case method
      "initialize" (result {:protocolVersion (if (protocol-versions (:protocolVersion params))
                                               (:protocolVersion params)
                                               "2024-11-05")
                            :capabilities {:tools {}}
                            :serverInfo server-info
                            :instructions instructions})
      "ping" (result {})
      "tools/list" (result {:tools (mapv #(dissoc % :call) tools)})
      "tools/call" (result (call-tool root tools params))
      (when (some? id)
        {:jsonrpc "2.0" :id id :error {:code -32601 :message (str "Method not found: " method)}}))))

(defn offered
  "The tool definitions this server offers of `selected` (names). Attached evaluation is offered
   where it is supported: under Claude Code, which tells its MCP servers their session
   (formwork.attach/supported-harnesses)."
  [selected]
  (let [harness? (and (some #{"attached-eval"} selected)          ; formwork.attach only when asked for
                      (seq ((requiring-resolve 'formwork.attach/env-session-ids))))]
    (mapv tool-defs (filter #(and (tool-defs %) (or harness? (not= "attached-eval" %))) selected))))

(defn serve
  "Reads requests from stdin until it closes. stdout carries only protocol messages."
  [{:keys [project tools]}]
  (let [root (project/root (or project "."))
        selected (or (some-> tools (str/split #",")) default-tools)
        unknown (remove tool-defs selected)
        attached? (some #{"attached-eval"} selected)
        harness? (and attached? (seq ((requiring-resolve 'formwork.attach/env-session-ids))))
        tools (offered selected)
        out *out*]
    (when (seq unknown)
      (binding [*out* *err*] (println "formwork mcp: unknown tools ignored:" (str/join ", " unknown))))
    (when (and attached? (not harness?))
      (binding [*out* *err*]
        (println "formwork mcp: clj_attached_eval is not offered: attached evaluation is supported in Claude Code (which sets CLAUDE_CODE_SESSION_ID) and Pi only")))
    (try (project/snapshot! root {}) (catch Exception _ nil))
    (binding [*out* *err*]                       ; nothing but protocol messages may reach stdout
      (loop []
        (when-let [line (read-line)]
          (when-not (str/blank? line)
            (let [response (try (handle root tools (json/parse-string line true))
                                (catch Exception e
                                  {:jsonrpc "2.0" :id nil :error {:code -32700 :message (str "Parse error: " (ex-message e))}})
                                (catch StackOverflowError _
                                  {:jsonrpc "2.0" :id nil :error {:code -32700 :message "Parse error: nested too deeply"}}))]
              (when response
                (binding [*out* out]
                  (println (json/generate-string response))
                  (flush)))))
          (recur))))
    (project/stop-daemon! root)
    0))
