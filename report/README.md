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

The library is distributed only as a git dependency on formwork's repository, at formwork's
release tags. It has no releases, registry or version numbers of its own: the library of
formwork 0.4.0 is the one at tag `v0.4.0`.

```clojure
;; deps.edn: in the alias you develop with, never in :deps
{:aliases
 {:dev {:extra-deps {io.github.mapidentity/formwork-report
                     {:git/url "https://github.com/mapidentity/formwork.git"
                      :git/tag "v0.4.0"
                      :git/sha "SHA"
                      :deps/root "report"}}}}}
```

- **`:git/sha`** is required: the Clojure CLI and Babashka refuse a `:git/tag` alone ("coord
  with missing sha"). Use the first 7 characters of the commit the tag names. The release notes
  of each release give the exact value (on GitHub and in `docs/releases/` on the main branch),
  and you can look it up yourself: `git ls-remote https://github.com/mapidentity/formwork.git
  'refs/tags/v0.4.0^{}'`. The tools check that the tag names that commit.
- **`:git/url`** is needed because the library's name is not the repository's.
- **`:deps/root "report"`** puts only this directory's `src` on your classpath: none of
  formwork's own code, its adapters, tests or tools. The library has no dependencies.
- Do not run `clojure -X:deps git-resolve-tags` on this entry: it fills in the SHA but drops
  `:deps/root` (tested with the Clojure CLI 1.12.8.1686), and resolution then fails.

Your application never needs it: keep it in the alias, and call it from `dev/` code only. The
production classpath, and anyone who does not use the live loop, never sees it.

**Babashka** (`bb.edn`, the same coordinate under `:deps`): Babashka resolves it without Java
(tested with 1.13.231 and no `java` on the PATH).

**Updating** is changing the tag and its SHA to a later release's. **Working on the library
itself**, point the alias at a checkout instead:

```clojure
;; deps.edn: clojure -M:dev:report-local
{:aliases {:report-local {:override-deps {io.github.mapidentity/formwork-report
                                          {:local/root "../formwork/report"}}}}}
```

In `bb.edn`, replace the coordinate with `{:local/root "../formwork/report"}`.

Once resolved, the library is in your git library cache (`~/.gitlibs`) and resolves again
without network. Resolving it is your project's ordinary dependency step: formwork itself never
downloads it, and formwork's hooks never download anything.

Leiningen, or no git dependencies: copy `src/formwork/report.clj` into your development source
directory.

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
not waited for. Nothing is shared unless you call `show!`. What you share becomes part of the
agent's conversation, and so goes to whatever model the agent uses: a cloud provider's, unless
it runs locally. Share development data only.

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

A pointer is delivered at most once, never twice: if the hook fails after taking it, or the
harness loses what formwork attached, it is gone, and the developer points again. The rules: [loop-design.md §6](../docs/loop-design.md#6-pointing).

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

Everything is in `formwork.report`. Every function returns quickly and never throws into your
code: `load!` and `check!` rethrow your own function's exception, the same object, and nothing
else. When reporting fails (an unwritable directory, a report too large), the call returns as
when it is off and `(status)` counts it as dropped; your function's value or exception is never
changed. With `FORMWORK_REPORT=off`, nothing is written or attempted.

| function | what it reports | returns |
|---|---|---|
| `(watching! {:loader "…" :paths ["src"] :root dir})` | that this process loads files under these paths when they change (formwork then waits for its report after an edit) | true, or nil when not recorded |
| `(load! path f)`, `(load! path {:ns … :note …} f)` | calls `f`, your load of the file; then the file's content hash (when it held the same text before and after), the outcome, the error's message and position, the compiler's warnings | what `f` returns; rethrows what it throws |
| `(loaded! path {:content text})`, `(failed! path ex {:content text})` | the same, for a loader that reports after the fact and knows the text it read (`:content`, or `:hash`) | the event id, or nil when not written |
| `(batch f)` | groups the loads inside `f` as one reload (formwork names the other failures of the same reload) | what `f` returns |
| `(check! name f)` | a check that ran in this process (`f` returns true/false or `{:passed? … :summary …}`; a throw counts as failed) | what `f` returns; rethrows |
| `(pointed! address)`, `(pointed! address {:via "inspector" :to {:session id} :ttl-s 600})` | the developer points at a place: facets `:file` `{:path :line :col}`, `:var`, `:ns` | the event id, or nil |
| `(show! value)`, `(show! value {:label … :address … :to … :ttl-s …})` | a value the developer shares, printed with limits | the event id, or nil |
| `(sessions)`, `(sessions {:all? true})` | nothing: reads the agent sessions working on this project, most recent first (`:session :harness :label :active-at`) | a vector |
| `(status)` | nothing: where it writes, how many reports it wrote and dropped, the last problem | a map |
| `(content-hash text-or-bytes)` | nothing: the protocol's hash, `"sha256:…"` | a string |
| `version` | | the formwork release it is part of, `"0.4.0"` |

## Compatibility

- **Clojure 1.10 or later on Java 11 or later, and Babashka** (tested: Clojure 1.12.4 on Java 25,
  Babashka 1.13.231). No dependencies. Linux and macOS; without POSIX file permissions (Windows)
  it writes nothing.
- **Three things have versions, and only one decides compatibility:**
  - the **formwork release** (`v0.4.0`): the tag you depend on, and `version` here;
  - the **library's API**: the functions above. Experimental, like the whole live loop: a later
    release may change them, and its changelog says so;
  - the **loop protocol** (`:v 1` in every line, [loop-protocol.md](../docs/loop-protocol.md)):
    this decides whether an installed formwork understands your reports. Within version 1 only
    additions are made, so any formwork from 0.4.0 on reads what any library of version 1
    writes. A formwork that meets a version it does not know ignores those reports and says so
    in `formwork doctor`; it never guesses their meaning. A new formwork release does not by
    itself mean a new protocol version.
- The library in your project and the formwork your agent runs need not be the same release.
- **Independent of formwork, adapters and nREPL.** Without formwork it only writes files nobody
  reads; it starts no thread and opens no port.

## Examples in real projects

Local patches, not proposed upstream, with scripted runs: conj-2026 (a file watcher and an
inspector, with a session chooser) and parens-to-production (a NIO watcher with a tools.reader
load for views, a dev WebSocket relay): [examples/loop](../examples/loop/README.md).

## Tests

`bb test:report` in the formwork repository runs `report/test` in Babashka and, when the Clojure
CLI is installed, on the JVM. Then `test/report_dependency.clj` resolves the library from a
throwaway git repository the way a project does (tag and SHA, `:deps/root`), on the JVM and on
Babashka without Java. It checks that only `report/src` reaches the project, that a tag pins
the version and a newer one updates it, that a local override works, and that a resolved
dependency resolves again with the repository unreachable. CI runs both on Linux and macOS.
