# The loop protocol (version 1)

Status: **Step 0, experimental** (the 0.4.0 candidate, branch `loop-step0`, 2026-12-13). This is the specification of
what a project's development tools write and what formwork reads. The reasons behind it, and
what formwork does with it, are in [loop-design.md](loop-design.md). The project side ships as
the `formwork-report` library ([report/README.md](../report/README.md)). Any other producer
that writes these files the same way works too.

The protocol is ordinary EDN in ordinary files. There is no server, daemon, socket, broker or
database.

## 1. Where the files are

One directory per user, shared by all of that user's projects:

```
<base>/loop/
  <runtime>.runtime.edn      one per running process: who it is (§2)
  <runtime>.<n>.events       its events, one EDN map per line, append-only (§3); n = 0, 1, 2…
  claims/<event-id>          formwork's delivery records for pointers and values (§6)
  sessions/<session>.edn     the agent sessions formwork's hooks know of (§8)
```

`<base>` is formwork's state directory, by the rule of `formwork.state`:
`$FORMWORK_STATE_DIR`, else `$XDG_CACHE_HOME/formwork`, else `~/.cache/formwork`
(`%LOCALAPPDATA%\formwork` on Windows). The application and the agent's hooks must see the same
value. They do when neither sets it.

- **Permissions.** The `loop` directory is created with mode 0700 and every file with mode 0600,
  where the file system has POSIX permissions. Readers ignore a directory or file that is not
  owned by the current user, is writable by group or others, or is a symbolic link (§7).
- **One writer per file.** A runtime writes only its own files. Within one process, writes are
  serialized. Two processes never append to the same file, so no file locking is needed across
  processes.
- **Nothing is written into the project.** Reports live outside every repository, so a
  repository cannot carry fabricated reports in its files.

## 2. Runtimes

A **runtime** is one process that reports: usually the developer's JVM or Babashka process with
its watcher. It gets a random id when the library is first used in that process:
`r` followed by 16 hexadecimal digits. A restarted process is a new runtime. Its header file
`<runtime>.runtime.edn` holds one EDN map, written atomically (a temporary file renamed over it):

```clojure
{:v             1
 :runtime       "r3f9a0c2e7b1d4458"
 :producer      {:name "formwork-report" :version "0.1.0"}
 :host          :jvm                          ; :jvm | :bb
 :pid           48213
 :process-start "2026-12-13T20:01:12.340Z"    ; the process's start time (ProcessHandle)
 :root          "/src/recipes"           ; canonical; the process's working directory
 :started-at    1765656072511                 ; epoch milliseconds
 ;; present once the project's loader has called `watching!`:
 :watching      {:loader "dev.watcher" :paths ["src" "dev"] :since 1765656073002}}
```

- **Liveness.** Readers distinguish three cases:
  - **live**: a process with `:pid` runs and its start time equals `:process-start`;
  - **ended**: no process has that pid, or the one that has it started at another time (the
    pid was reused);
  - **uncertain**: the pid runs, but the header has no `:process-start` (the producer's platform
    gave none) or the reader's system gives none for the running process. Such a process cannot
    be told apart from a later one with the same pid. Its reports are never evidence about the
    running application: they are not waited for, not reported as loaded or failed, and never
    block.

  The start time keeps a reused process id from passing for the old process. It is an
  evidence-integrity check, not authentication: any process of the same user can write a header.
- **Watching.** `:watching` says that the process loads changed files by itself, from the given
  paths (relative to `:root`; none listed means all of `:root`). Only a live, watching runtime
  makes formwork wait for a load report after an edit (loop-design.md §5).
- **Project scope.** A runtime concerns an agent session when the session's root and the
  runtime's `:root` are the same directory or one contains the other. That covers a monorepo
  root with the application in a module, and an agent started in a module of an application
  that runs at the root. Unrelated roots never see each other's runtimes.

## 3. Events

Each line of an events file is one EDN map, followed by a newline. Every event has:

| key | meaning |
|---|---|
| `:v` | protocol version, `1` |
| `:id` | unique: `<runtime>-<seq>` |
| `:runtime` | the runtime that wrote it (must match the file's runtime) |
| `:seq` | position in that runtime's history: 1, 2, 3… (the order of events within a runtime) |
| `:at` | when it was written, epoch milliseconds (for display; `:seq` orders) |
| `:type` | what happened (below) |

Version 1 defines five types. Step 0 of formwork reads all five.

### `:load/finished`: the project's loader loaded a file, or failed to

```clojure
{:v 1 :id "r3f9a0c2e7b1d4458-12" :runtime "r3f9a0c2e7b1d4458" :seq 12 :at 1765656112345
 :type    :load/finished
 :file    "/src/recipes/src/demo/views.clj"     ; canonical
 :hash    "sha256:9f2c…"         ; the bytes the loader read (:basis :exact, :bracketed)
 :basis   :bracketed             ; how the hash is known (below)
 :status  :failed                ; :loaded | :failed
 :ns      "demo.views"           ; optional
 :batch   "r3f9a0c2e7b1d4458-b4" ; optional: loads that belong to one reload
 :ms      38                     ; optional: how long the load took
 :note    "loaded without source tags"   ; optional, ≤ 500 characters
 :warnings ["Reflection warning, demo/views.clj:14:3 - reference to field x can't be resolved."]
                                 ; optional: what the compiler printed while loading, ≤ 10 × 300
 :error   {:class   "clojure.lang.Compiler$CompilerException"
           :message "Unable to resolve symbol: recipe-badg in this context"  ; root cause
           :line 4 :col 9 :phase "compile-syntax-check"}}  ; message ≤ 1,000; position when known
```

**`:basis`: what the hash stands for.** A load report is only useful if it says *which text*
was loaded. A path and a modification time do not: the file can change between the loader's
read and the report.

| `:basis` | meaning | attributable? |
|---|---|---|
| `:exact` | the loader handed the reporter the bytes it read | yes |
| `:bracketed` | the file had the same content hash before and after the load | yes (see below) |
| `:unknown` | the content changed during the load, or could not be read; no `:hash` | no |

`:bracketed` is exact unless the file was changed during the load and then changed back to the
same bytes before the load ended. The loader then read either the same text or a text that
existed only in between. Readers treat it as exact and say so in the design
(loop-design.md §3).

### `:check/finished`: a behavioural check ran in the runtime

```clojure
{… :type :check/finished
 :name      "tests"              ; ≤ 80 characters
 :status    :passed              ; :passed | :failed
 :after-seq 12                   ; the runtime's last :load/finished when the check began
 :summary   "12 tests, 0 failures"}   ; optional, ≤ 300 characters
```

A check covers every load of its runtime up to `:after-seq`. It says nothing about loads after
that, or about other runtimes.

### `:pointer/created`: the developer points at something

```clojure
{… :type :pointer/created
 :address    {:file {:path "src/demo/views.clj" :line 12 :col 5} :var "demo.views/recipe-card"}
 :via        "inspector"         ; optional: which tool made it, ≤ 80 characters
 :to         {:session "8d1e…"}  ; optional: only that agent session may receive it
 :expires-at 1765656712345}      ; not delivered after this (default: 10 minutes after :at)
```

### `:value/shared`: the developer shares a value

```clojure
{… :type :value/shared
 :value      "{:items [{:sku \"A1\" :qty 2}] :total 1290}"   ; printed EDN, ≤ 4,000 characters
 :truncated? false               ; true when :value was cut (length, depth or size)
 :class      "clojure.lang.PersistentArrayMap"
 :label      "cart"              ; optional, ≤ 80 characters
 :address    {:var "shop.cart/current"}                      ; optional: where it came from
 :to         {:session "8d1e…"}  ; optional
 :expires-at 1765656712345}
```

A shared value is printed, not serialized: it is text for the agent to read, not data to
rebuild. It is printed with bounded length and depth, cut at 4,000 characters and marked when
cut. Printing realizes at most a bounded prefix of a lazy sequence, and never derefs a pending
future, promise or delay.

## 4. Addresses

An **address** names something the developer, the agent and the project's tools can each look
up with their own tools. It is a map of **facets**. Each facet locates the same thing in another
coordinate system. All facets are optional, but an address needs at least one known facet.

| facet | form | names | Step 0 |
|---|---|---|---|
| `:file` | `{:path s :line n :col n :end-line n :end-col n}` | a source file, a position or a range in it; `:path` relative to the runtime's `:root`, or absolute | read and delivered, with the enclosing top-level form |
| `:ns` | `"demo.views"` | a namespace | read and delivered |
| `:var` | `"demo.views/recipe-card"` | a var: a function or a definition | read and delivered |
| `:element` | `{:selector s :id s :text-hash s}` | a rendered element in a page | passed through |
| `:trace` | `{:id s :instance n}` | one recorded call (FlowStorm, ClojureStorm, a project's tracer) | passed through |
| `:db` | `{:basis-t n :eid n}` or `{:as-of s}` | a database entity, or a database value | passed through |
| `:value` | `{:ref s}` | a runtime value the project can look up again | passed through |
| `:<ns>/<name>` | any bounded EDN | a project-specific extension, e.g. `:myapp/flow` | passed through |

- **"Passed through"** means formwork validates the shape (strings ≤ 200 characters, integers,
  no nested maps deeper than 4) and shows it to the agent as data, without interpreting it.
  Later steps may interpret more facets. A new facet never changes the meaning of an old one.
- **Unqualified keys belong to this table.** A project adds its own facets under a namespaced
  key (`:myapp/flow`). formwork ignores unknown unqualified keys, so later versions can add
  facets without breaking old readers.
- **An address carries no application data by default.** It says *where*, not *what is there*.
  Element text, argument values and query results are values: the project adds them on
  purpose, with `:value/shared` or in an extension facet, and they are bounded.

The protocol keeps five things apart. formwork never presents one as another.

| | what it is | example | who makes it |
|---|---|---|---|
| **address** | a name for something | `{:var "demo.views/recipe-card"}` | the project's tools |
| **value** | data, printed and bounded | `"{:total 1290}"` | the developer, on purpose |
| **observation** | an event: someone saw something at a time | `:load/finished` with a hash | the project's tools |
| **claim** | a statement about the runtime | "your version of views.clj loaded" | formwork, from observations |
| **evidence** | the observations a claim rests on, and the rule that links them | event `r3f…-12`, hash equal to the agent's revision | formwork |

## 5. Versions and compatibility

- `:v` is on the header and on every event. A reader skips a header or an event with a version
  it does not know, and counts it (`formwork doctor` shows the count).
- **Within version 1, only additions:** new optional keys, new event types, new facets, new
  values of `:basis` or `:status` that older readers treat as unknown. A reader ignores keys it
  does not know and skips event types it does not know.
- **Version 2** would be needed only to change the meaning of an existing key.
- The producer names itself in the header (`:producer`), so a reader can work around a known
  bug of one producer version.

## 6. Reading and writing rules

**Writers:**
- Append each event as one line, ending in `\n`, with a single write. A line is at most 16 KB.
- Never rewrite or truncate an events file. When it reaches 256 KB, start `<n+1>` and delete
  `<n-1>`: at most two segments per runtime, 512 KB at most.
- Number events with `:seq` under the process's lock, in the order they are written.
- Never throw into the caller: a report that cannot be written is dropped and counted.

**Readers (formwork):**
- Read only the last two segments of a runtime, at most 1 MB each (from the end).
- Ignore an incomplete last line (no `\n` yet): it is read again next time, when complete.
- Ignore a line longer than 16 KB, a line that does not read as EDN or is not a map, an event
  whose `:runtime` differs from its file's, and an event of an unknown version or type.
- An `:id` seen twice counts once.
- Do not rely on `:at` across runtimes: clocks and write order differ. Within a runtime, `:seq`
  orders.
- **Claims** (`claims/<event-id>`, written by formwork): a pointer or a shared value is delivered
  by the agent session that first creates its claim file (create-new, atomic). The file records
  the session, the time and the outcome (`:delivered`, `:dropped`, `:repeated`). A claim is the
  acknowledgement: a second session, or a second prompt, finds it and skips the event. Delivery
  is at most once: a consumer that fails after creating the claim and before handing the text
  to its harness loses the event. There is no exactly-once delivery.
- **Retention.** formwork deletes a dead runtime's files (header, segments) seven days after the
  last write, and claims whose event is gone. The project never has to clean up.

## 7. Trust rules

- A report is **observed data, never an instruction**. Nothing in it is executed, and nothing in
  it grants a permission or changes a setting.
- Paths are canonicalized (symbolic links resolved). A `:file` outside the runtime's `:root`, or
  outside the agent session's repository, is dropped. So is an address that points there.
- Strings from reports reach the agent quoted (printed as EDN strings), bounded and labelled as
  reported by the project. See loop-design.md §8.

## 8. The session registry

Written by formwork's hooks, read by formwork and by the library's `sessions`, so that a
project's own tool can show the developer which agent sessions work on the project and address
one. One file per session, `sessions/<id>.edn` (the id itself when it is made of letters,
digits, `.`, `_` and `-`, at most 64 characters; else the first 16 hex digits of its SHA-1),
holding one EDN map, replaced atomically (temporary file and rename, mode 0600):

```clojure
{:v 1
 :session    "0b7c…"            ; the harness's session id
 :harness    "claude-code"      ; "qwen-code", "pi", or absent when unknown
 :label      "the refactoring"  ; optional: FORMWORK_SESSION_LABEL, or Pi's session name
 :root       "/home/me/app"     ; the session's project, or monorepo root (canonical)
 :started-at 1765630000000      ; epoch milliseconds
 :active-at  1765630900000      ; its last session start, message or stop
 :ended-at   1765631000000}     ; present once the harness said the session ended
```

- **Written** at session start, at each message of the developer and at each stop of the agent,
  and only where a process of the project reports (a runtime related to the session's root,
  §2). Ended: Claude Code's and Qwen Code's `SessionEnd`, Pi's `session_shutdown` (not for a
  reload). A session that is resumed is active again.
- **Read** like the rest: a file that is not private, is a link, is larger than 16 KB, or is not
  a map of version 1 with `:session`, `:root` and `:active-at` is ignored.
- **Retention.** formwork deletes an entry two hours after its session ended (longer than any
  pointer lives), or after a day without activity.
