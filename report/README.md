# formwork-report

A small library for a project's **development** tools: it lets them tell an AI coding agent
what they observed in the running application. Status: **experimental** (Step 0 of formwork's
live development loop, [docs/loop-design.md](../docs/loop-design.md)).

- Your loader loaded the agent's edit, or failed to: the agent hears it next to the edit.
- You point at something in your running application (an inspector click, a REPL call): the
  address is attached to your next message to the agent.
- You share a value from your REPL: it is attached to your next message, printed with limits.

It writes EDN lines to files outside the project ([the loop protocol](../docs/loop-protocol.md)),
which formwork's hooks read. It loads, watches and evaluates nothing, starts no thread and opens
no port. It works without formwork, without an agent and without nREPL: then it only writes
files that nobody reads. One namespace, `formwork.report`, no dependencies, for Clojure 1.10 or
later on Java 11 or later, and for Babashka.

## Add it, for development only

```clojure
;; deps.edn
:aliases
{:dev {:extra-deps {io.github.mapidentity/formwork-report
                    {:git/url "https://github.com/mapidentity/formwork"
                     :git/sha "<a commit of the formwork repository>"
                     :deps/root "report"}}}}
```

Version 0.1.0, versioned apart from formwork. It is prepared for Clojars as
`io.github.mapidentity/formwork-report` but **not published yet** ([PUBLISHING.md](PUBLISHING.md));
until it is, use the git dependency above or a local copy.

Leiningen, or no git dependencies: copy `src/formwork/report.clj` into your development source
directory. Nothing in production needs it, and nothing in your application should require it:
call it from `dev/` code only.

## Loader feedback

Wrap the call that loads one file. `load!` returns what your load returns and rethrows what it
throws, the same exception; a reporting problem never changes either.

```clojure
(require '[formwork.report :as report])

(report/watching! {:loader "dev.watcher" :paths ["src" "dev"]})   ; once, when your watcher starts

(report/load! path #(load-file path))                             ; instead of (load-file path)
(report/batch (fn [] (doseq [p changed] (report/load! p #(load-file p)))))   ; one reload of several
```

`load!` hashes the file before and after your load. When both are equal, the report says
exactly which text was loaded, and formwork can tell the agent "your edit loaded" or "your edit
failed to load: …". When the file changed during the load, the report says the version is
unknown, and formwork tells nobody it was theirs. It also passes on compiler warnings printed
while loading (to `*err*`, which still prints them).

A loader that reads the file itself and already catches its own errors can report directly. Pass
the text it read, so the report says which version:

```clojure
(report/loaded! path {:content text :ns "demo.views"})
(report/failed! path exception {:content text})
```

### conj-2026 (`dev/dev/watcher.clj`, commit 78d75fc)

```clojure
;; in start-watcher!, after (prime-tracker!)
(report/watching! {:loader "dev.watcher" :paths ["src" "dev"]})

;; in load-one!, the body of the try
(report/load! path #(if (view-file? path) (inspector/tr-load! path) (load-file path)))

;; in reload-clojure!, around the reduce over the tracker's load list
(report/batch (fn [] (reduce …)))
```

### parens-to-production (`dev/hot_reload.clj`, commit 409213d)

```clojure
;; in start-file-watcher
(report/watching! {:loader "hot-reload" :paths ["src"]})

;; in load-changed-file, around the existing load
(report/load! path #(if (view? path) (inspector-load/reload-changed! path) (load-file path)))
```

Its own `catch` (which warns the browser) stays as it is: `load!` rethrows into it.

### tools.namespace `refresh`, and other loaders you do not control

`refresh` reads and loads the files itself, so a report from outside cannot say which text it
loaded, and formwork then attributes nothing to the agent. Step 0 has no ready-made call for it:
use `load!` where your code performs the per-file load, as both projects above do.

## Pointing

From your inspector, an editor command or the REPL:

```clojure
(report/pointed! {:file {:path "src/demo/views.clj" :line 12 :col 5}
                  :var  "demo.views/recipe-card"}
                 {:via "inspector"})
```

The next message you write to the agent arrives with the place, the enclosing top-level form
and the line itself. An address names things; it carries no application data. Its facets are in
[the protocol](../docs/loop-protocol.md#4-addresses): `:file`, `:ns`, `:var` are shown to the
agent; `:element`, `:trace`, `:db`, `:value` and your own namespaced keys (`:myapp/flow`) are
passed through, bounded.

conj-2026's inspector already turns a click into `file:line:col` for the editor
(`dev/dev/editor.clj`, `handle-open!`, after `resolve-src` confined the path). One more message
type sends it to the agent instead:

```clojure
;; dev/dev/editor.clj, in handle-msg!
"point" (when-let [f (resolve-src (:src msg))]
          (report/pointed! {:file {:path (.getPath f) :line (:line msg) :col (:col msg)}}
                           {:via "inspector"}))
```

plus a gesture in the browser script that sends `{"type": "point", …}` where it now sends
`"open"`.

### Sharing a value

```clojure
(report/show! @cart {:label "cart"})
```

Printed with at most 50 items per collection, 6 levels and 4,000 characters, and marked when
cut. A lazy sequence is realized only as far as printed; a pending future, promise or delay is
not waited for. Whatever you share reaches the agent and its model provider: share development
data only.

### Several agents

```clojure
(report/sessions)
;; => [{:session "3f2a…" :harness "pi" :label "tests" :root "/home/me/app"
;;      :started-at 1765630000000 :active-at 1765630900000}
;;     {:session "0b7c…" :harness "claude-code" :root "/home/me/app" …}]

(report/pointed! address {:via "inspector" :to {:session "3f2a…"}})
```

`sessions` lists the agent sessions working on this project, as formwork's hooks note them,
the most recently active first: at each session's start, message and stop, and until it ends
or has been silent for two hours. A session gets a `:label` from `FORMWORK_SESSION_LABEL` in
the environment its harness was started with, or from Pi's session name (`pi --name`).

- With **one session**, a pointer without `:to` goes to it, with your next message to it.
- With **more than one**, a pointer without `:to` goes to none: formwork tells you so in each of
  them, and the pointer expires. Let the developer choose in your tool (a menu of
  `:harness`, `:label` and `:active-at`) and pass `:to`.
- With **none**, it waits for the first session that gets a message, until it expires.

A pointer is delivered at most once: if the harness loses what formwork attached, it is gone,
never doubled. The rules: [loop-design.md §6](../docs/loop-design.md#6-pointing).

## Checks

A check that runs in your running process (a test watcher) can say whether it passed after the
agent's change loaded:

```clojure
(report/check! "tests" #(let [r (run-my-tests)] {:passed? (zero? (:fail r)) :summary (str r)}))
```

## Switching it off, and finding out what it does

- `FORMWORK_REPORT=off`, or the system property `formwork.report=off`: every call does nothing
  (`load!` and `check!` still call your function).
- `(report/status)`: where it writes, how many reports it wrote and dropped, the last problem.

## Where the reports go

`$FORMWORK_STATE_DIR/loop`, else `$XDG_CACHE_HOME/formwork/loop`, else
`~/.cache/formwork/loop`: one file per running process, readable by you only (0600, in a 0700
directory), at most 512 KB per process. The agent's hooks must see the same environment
variables as your application; they do when neither sets them.

## API

Everything is in `formwork.report`. Every function returns quickly, never throws into your code
(except `load!` and `check!` rethrowing your own exception) and does nothing with
`FORMWORK_REPORT=off`.

| function | what it reports | returns |
|---|---|---|
| `(watching! {:loader "…" :paths ["src"] :root dir})` | that this process loads files under these paths when they change (formwork then waits for its report after an edit) | nil |
| `(load! path f)`, `(load! path {:ns … :note …} f)` | calls `f`, your load of the file; then the file's content hash (when it held the same text before and after), the outcome, the error's message and position, the compiler's warnings | what `f` returns; rethrows what it throws |
| `(loaded! path {:content text})`, `(failed! path ex {:content text})` | the same, for a loader that reports after the fact and knows the text it read (`:content`, or `:hash`) | nil |
| `(batch f)` | groups the loads inside `f` as one reload (formwork names the other failures of the same reload) | what `f` returns |
| `(check! name f)` | a check that ran in this process (`f` returns `{:passed? … :summary …}`) | what `f` returns; rethrows |
| `(pointed! address)`, `(pointed! address {:via "inspector" :to {:session id} :ttl-s 600})` | the developer points at a place: facets `:file` `{:path :line :col}`, `:var`, `:ns` | the event id, or nil |
| `(show! value)`, `(show! value {:label … :address … :to … :ttl-s …})` | a value the developer shares, printed with limits | the event id, or nil |
| `(sessions)`, `(sessions {:all? true})` | nothing: reads the agent sessions working on this project, most recent first (`:session :harness :label :active-at`) | a vector |
| `(status)` | nothing: where it writes, how many reports it wrote and dropped, the last problem | a map |
| `(content-hash text-or-bytes)` | nothing: the protocol's hash, `"sha256:…"` | a string |
| `version` | | `"0.1.0"` |

## Compatibility

- **Clojure 1.10 or later on Java 11 or later, and Babashka** (tested: Clojure 1.12.4 on Java 25,
  Babashka 1.13.231). No dependencies. Linux and macOS; without POSIX file permissions (Windows)
  it writes nothing.
- **Loop protocol version 1** ([loop-protocol.md](../docs/loop-protocol.md)). Library and
  formwork are versioned apart; the protocol version is in every line. formwork reads version 1
  and skips lines of versions it does not know; a library that writes a new version needs a
  formwork that reads it.
- **Independent of formwork, adapters and nREPL.** Without formwork it only writes files nobody
  reads; it starts no thread and opens no port.

## Examples in real projects

Local patches, not proposed upstream, with scripted runs: conj-2026 (a file watcher and an
inspector, with a session chooser) and parens-to-production (a NIO watcher with a tools.reader
load for views, a dev WebSocket relay): [examples/loop](../examples/loop/README.md).

## Tests and the jar

`bb test:report` in the formwork repository runs `report/test` in Babashka and, when the Clojure
CLI is installed, on the JVM. `bb report:jar` builds the jar and pom reproducibly;
`bb report:check-jar` builds twice, compares, and runs the same tests against the jar as a
Maven dependency.
