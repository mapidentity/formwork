# formwork and the project's own nREPL: design

Status: **proposed, for review** (2026-12-13). Nothing here is implemented. Every default stays
as it is: the `clj_eval` tool is off, and when it is switched on it evaluates in a process formwork
starts. Claims are marked as in [DESIGN.md](DESIGN.md): **[measured]** (research report),
**[tested]** (here: a scripted probe against real servers on 2026-12-13, Appendix A),
**[read]** (in another project's source, at the version named), **[judgment]**, **[hypothesis]**.

Guiding principle: *formwork adapts to the project's development environment without taking
ownership of it.*

Why now: a team that ran 0.2.0 on a production code base asked for evaluation in the REPL their
project already runs (DESIGN.md §7, "Open from the same report"). People who work REPL-first keep
one long-lived process with the application loaded, its data and connections open; formwork's own
REPL is a second process without any of that.

## Summary

- **One more backend, no new tool.** An `nrepl` evaluation runtime behind the existing
  `clj_eval` tool and `formwork eval` command, with the same parameters.
- **Found only next to the code.** `.nrepl-port` files from the module up to the session root,
  or an explicit setting. No port or process scanning, no default ports, never a non-loopback
  host from a project file.
- **Used only when a person says so, per project.** `formwork attach`, run by the user, records
  the grant outside the repository. Finding a REPL changes nothing, and no project file can grant it.
- **The REPL stays the developer's.** formwork opens one session per call and closes it. It
  interrupts only its own evaluations. It never starts, stops, restarts, resets or changes the
  classpath, and hooks never evaluate there. It reloads only what the agent changed, only right
  before the agent's own evaluation, only if the person who granted access chose that, and never
  where the project loads its own files, with a watcher or a loader of its own. There it also
  refuses the agent's own loading forms, which would undo the project's loading (§5).
- **What survives and what doesn't.** Deadlines (by interrupt), bounded printing, an output cap,
  error reports and a report of where a call waits all survive. Stopping a busy loop does not
  (only where the developer's JVM allows nREPL's own JVMTI stop), and neither do restarts.
  **[tested]** Reloading survives in a narrower form: the namespaces the agent changed and the
  dependents that captured them, without the clean slate.
- **The agent is told.** Which runtime, that it holds live state, which module it serves, and
  which safeguards are missing: in the tool description and in a header on the first result.
  `formwork doctor` shows the same, plus the discovery source and the grant.
- **No new dependency.** A client of about 300 lines on the bencode library built into
  Babashka. It needs no Java on the client machine. **[tested]**

## 1. What formwork has today

**The REPL feature** (`src/formwork/cli.clj` `eval-code`, `project.clj` "REPL daemon",
`resources/formwork/repl_server.clj`, `bb_repl_server.clj`, `hang.clj`; opt-in through `:tools`):

| step | what formwork does | assumes formwork owns the process? |
|---|---|---|
| start | starts a daemon per project: `java -cp <clojure -Spath> clojure.main repl_server.clj` (or `lein classpath`, or `bb`), in its own session (`setsid`), on a loopback port with a token file (0600) | yes |
| before each evaluation | `refresh!`: reloads changed project namespaces and their loaded dependents in dependency order, each from a clean slate (vars unmapped except `defonce`) | **yes**: unmapping vars of a namespace the developer has loaded would break their running system |
| evaluation | on a fresh thread, `*ns*` = `user` or the requested namespace (required if not loaded); `*1`…`*e` reset per request; forms evaluated one by one, stopping at the first error | partly (the requiring) |
| bounds | output over 12,000 chars aborts the evaluation (a writer that throws); result echo with `*print-length*` 100, `*print-level*` 10, clipped at 3,000 chars | no |
| deadline and stalls | `hang.clj`, loaded into the JVM, watches the thread: the deadline (30 s, at most 600), and a stall (the whole JVM uses no CPU for 15 s while the thread waits on a promise, future, lock…), with a report of where project threads wait | **yes**: loads code into the JVM; "the whole JVM is idle" is false in a running application |
| a thread that ignores the interrupt | the response says `:stuck`; the client kills the daemon (`destroyForcibly`) and says "definitions made in it are lost"; a client socket timeout does the same | **yes** |
| lifecycle | restarted when `deps.edn`/`bb.edn` change; exits after 30 idle minutes; `formwork repl-stop` | **yes** |
| input | code with unbalanced delimiters is repaired and evaluated, with a note | no, but see §6 |

**Runtime selection today**: `:runtime` (jvm, lein, bb, none, auto; `formwork.runtime/select`)
says how formwork runs project code *in processes it starts*: tests and its own REPL. There is no
notion of who owns a runtime.

**Finding.** Every safeguard that makes the current REPL safe to hand to an agent depends on
owning the process. Those are: reloading from a clean slate, killing the JVM on a runaway, restarts
when the configuration changes, and code loaded into the JVM. None of them may carry over. What can
carry over:
- the tool and its parameters;
- the result rendering (`formwork.repl/format-eval`);
- the limits' values;
- the hang patterns, analysed outside the REPL (§7);
- the state directory for bookkeeping;
- the user-level store where trust is kept.

**What the research says about the REPL** **[measured]** (report §7.1, §7.7):
- It showed no pass-rate effect, which is why it is off by default.
- In 182 evaluations the model used it like `clojure -e`, to try scripts (median 554 characters).
  It rarely used it to inspect the system: 8 lookups of documentation or source, 4 macro
  expansions, 5 explicit reloads.
- Its measurable value was what it did unasked:
  - 23 evaluations first reloaded a namespace that had changed on disk;
  - 7 were stopped at their deadline, after which the REPL restarted;
  - 2 were stopped as stalled.
- Compute time per run fell by 50–64% because hangs no longer hung.

**How much the agent depends on the automatic reload** **[measured]**. This is an offline count
for this design over every recorded run that offered the REPL tool: 13 configurations, 667
evaluations (Appendix B).
- The agent reloaded a namespace itself in 21 evaluations (3%).
- 81 evaluations came right after an automatic reload. In 78 of them the agent had not asked for
  one. In at least 59 its code used a reloaded namespace by name, alias or `ns` argument; aliases
  made in earlier calls are not counted, so the true number is higher.
- 4 reloads failed, and the agent was told that the namespace was not loaded.

Without the automatic reload, those evaluations would have run the code from before the agent's
edit, and nothing would have said so: a stale success looks like any other. This is exposure,
not an outcome effect, because no experiment compared the REPL with and without reloading. It
does show that the model does not reload by itself, so a note asking it to would lean on a habit
it lacks.

An attached REPL cannot keep the restart. It can keep the reload in a narrower form (§5).
Attaching as a whole stays a convenience for teams that work REPL-first, not a research-backed
default.

## 2. Prior art and libraries

| project (version) | how it finds the REPL | sessions | timeout | consent, side effects |
|---|---|---|---|---|
| clojure-mcp 0.7.0 **[read]** | call parameter, configured `:port`, `.nrepl-port` in the project directory; a `list_nrepl_ports` tool scans with `lsof` and compares `user.dir` | one per port and purpose, kept in memory, checked with `ls-sessions`; never closed | 20 s, then `interrupt` (session + id) without waiting for the answer; a wall-clock deadline (timeout + 60 s) whose message tells the agent to "check that its JVM is alive (jstack) and restart it" | evaluation on in its recommended profile, marked destructive; loads a helper namespace and requires into the user's JVM; tells the agent to always `require … :reload`; can start an nREPL itself (opt-in); JVM-only, EPL-2.0 |
| clojure-mcp-light 0.2.3 (`clj-nrepl-eval`) **[read]** | `--port` required: falling back to `.nrepl-port` was removed "to prevent confusion about which server is being used"; `--discover-ports` reads the current directory's port files and scans with `lsof` | one per host:port, id in a temporary file per agent process and project, deleted by a SessionEnd hook; the nREPL session itself is never closed | socket read timeout (so a call that keeps printing never times out), then `interrupt` | no setting: the harness's permission for shell commands is the gate; Babashka, EPL-2.0, ~880 lines with the CLI |
| Calva Backseat Driver 0.0.51 **[read]** | none of its own: it evaluates through the editor's existing connection | Calva's | none found | evaluation tool on by default (made the default after 0.0.35); VS Code shows the code and the target REPL for confirmation; every call names who evaluates, and the result says when someone else evaluated in between; unbalanced code is rejected, not repaired; ClojureScript, MIT |
| brepl 2.8.0 **[read]** | `-p`, `.nrepl-port` walking up, `BREPL_PORT`, an `lsof` scan checked by evaluating `user.dir` | none (each evaluation in a throwaway session) | none | Babashka, MPL-2.0 |
| babashka/nrepl-client (unreleased) **[read]** | host and port only | a new session per call, never closed | none; waits for a status of exactly `["done"]`, so an `interrupted` reply hangs it | Babashka library, 79 lines, EPL-1.0 |
| jolt-nrepl-mcp 0.4.3 **[read]** | nearest `.nrepl-port` walking up; an `lsof` scan | one per connection, closed with it; a reader thread routes replies by id | 120 s, `interrupt` with id, 1.5 s grace, then drops the connection | runs on the Jolt runtime, not Babashka; EPL-2.0 |

**How clojure-mcp handles an existing REPL** **[read]**, in more detail, since the research
compared formwork with it (report §7.6):
- **Connection.** It opens a new TCP connection for every evaluation and remembers one session
  per port and purpose (the agent's evaluations, its own tools) in memory.
- **Restarts.** Before each use it checks the session with `ls-sessions` and clones a new one
  when the server forgot it, which covers a restarted REPL.
- **Kind of REPL.** It tells Clojure, Babashka, Basilisp and shadow-cljs apart from `describe`,
  plus an evaluation of `1` that looks for the `shadow.user` namespace.
- **The project directory.** It takes it from the REPL's `user.dir` unless configured. It
  compares `user.dir` with the working directory only when listing ports, as a plain string.
- **The REPL is left changed.** It never closes a session. It loads its helpers into the
  developer's JVM. It tells the agent to restart that JVM when a call does not return.

This design differs on all three: formwork closes its sessions, loads nothing into the
developer's process, and never advises a restart.

**nREPL itself** (1.8.0, 2026-10-02, the latest release; and its unreleased master) **[read]**:
- **Port file.** `nrepl.cmdline` writes `.nrepl-port` into the JVM's working directory and
  deletes it on a normal exit. Embedding with `start-server` writes none.
- **Binding and authentication.** The default bind is 127.0.0.1. Unix domain sockets and TLS
  are options. There is no authentication.
- **Sessions.** A session holds `*ns*`, `*1`…`*3`, `*e`, the print variables and more. Each
  session has its own thread, and its evaluations run in order.
- **Interrupt.** `interrupt` calls `Thread.interrupt` and waits 5 s. On JDK 20+ it then stops the
  thread through a JVMTI agent, but only if the JVM was started with `-Djdk.attach.allowAttachSelf`.
- **Printing.** The print middleware bounds each printed *value* (`quota`) and takes print
  options. Standard output is not bounded in 1.8.0.
- **Master changes that matter here:**
  - sessions close when the connection that cloned them closes (#512);
  - `out-quota`/`err-quota` (#501);
  - evaluation stops at the first exception (#517);
  - the `done` of an evaluation interrupted from another connection reaches its own connection (#498);
  - `TCP_NODELAY` removes a 40 ms delay per reply (#507).

**Babashka's server.** `bb nrepl-server` (1.13.231) reports nREPL 1.8.0. It writes
`.nrepl-port`, isolates `*ns*` and the print variables per session, supports `interrupt`,
`ls-sessions` and the print quota, and offers CIDER-style operations. **[tested]** The
`babashka.nrepl` library at an older commit (2026-04-20) has no `interrupt`, shares `*ns*`
between sessions on one connection and binds 0.0.0.0 by default **[read]**. So formwork must decide from the
`describe` reply, not assume.

**Conclusions** **[judgment]**:
- **Reuse what ships with Babashka** (`bencode.core`, the nREPL project's bencode library), and what
  every nREPL server already does: sessions, `interrupt`, the print middleware. That needs no new
  dependency, and Babashka stays the only requirement.
- **Write the client.** None of the Babashka clients is complete enough to reuse: none waits
  for its interrupt, bounds total time and output, and closes its sessions. The best-designed one
  does not run in Babashka. Copying EPL-licensed code would put EPL files into an MIT
  repository. A client is about 300 lines.
- **Take the lessons, not the code:**
  - check a remembered session before using it;
  - name the evaluator;
  - reject rather than repair code for a live process;
  - require an explicit target (clojure-mcp-light dropped the silent `.nrepl-port` fallback);
  - never tell an agent to restart someone's JVM;
  - never load helpers into it.

## 3. The runtime abstraction

One entry point (a new `formwork.eval`) used by `formwork eval`, the MCP `clj_eval` and the Pi
tool. A runtime is a description plus two operations:

```clojure
{:kind        :nrepl                ; :managed | :nrepl | :none
 :host        :jvm                  ; what evaluates: :jvm | :bb
 :owner       :developer            ; :formwork | :developer
 :live-state? true
 :module      "services/api"        ; relative to the session root
 :source      {:how :port-file :path "services/api/.nrepl-port"}   ; or :setting, :invocation
 :grant       {:granted "2026-12-13T09:12:00Z" :by :terminal}
 :versions    {:nrepl "1.8.0" :clojure "1.12.8" :java "25"}
 :safeguards  {:deadline :interrupt :hard-stop false :wait-report true :print-bounds true
               :output-cap :client :reload :formwork :restart false}}
;; :reload is :formwork (formwork reloads what the agent changed), :project (the project loads
;; its own files; formwork loads nothing and refuses the agent's loading forms) or :none (nobody
;; does; the agent is told what is stale and may reload by itself)

(evaluate! runtime {:code s :ns s :timeout-s n}) ;=> {:status :results :out :notes :header}
(report runtime)                                 ;=> lines for doctor
```

| | managed JVM (today) | managed Babashka (today) | **developer's nREPL, JVM** | **developer's nREPL, Babashka** | none |
|---|---|---|---|---|---|
| started by | formwork | formwork | the developer | the developer | — |
| live application state | no | no | **yes** | **yes** | — |
| reload before evaluating | changed namespaces and their dependents, from a clean slate | the same | **the namespaces the agent changed and the dependents that captured them, plain `require :reload`, if granted and the project does not reload by itself** (§5) | the same | — |
| deadline | watcher in the JVM; kill as last resort | timeout; kill | **interrupt only** | **interrupt only** | — |
| a busy loop | stopped (process killed) | stopped (process killed) | keeps running, unless the JVM allows nREPL's JVMTI stop | keeps running | — |
| stall / where it waits | early stop and report | — | report at the deadline | — | — |
| bounded printing, output cap | yes | yes | yes (print middleware; output cap in the client) | yes | — |
| needs on the client machine | JDK + Clojure CLI (or Leiningen) | Babashka | Babashka only | Babashka only | — |

**Selection** **[judgment]**, highest first:
1. **No grant, no attach.** Without a grant for the project (§6), the runtime is today's
   managed one (or none), whatever is discovered.
2. **An invocation override.** `FORMWORK_EVAL=managed` (or `formwork eval --managed`) uses
   formwork's own process for that call. `FORMWORK_NREPL=[host:]port` selects a target, but only
   one the grant allows.
3. **With a grant,** the granted REPL that serves the module (§4).
4. **If the granted REPL is not answering,** the call fails with a clear message. It does not
   fall back to the managed runtime: the two differ in live state and in reloading, and a silent
   switch would change what the agent's next evaluation means (Open decision 3).

`:runtime` keeps its meaning (how formwork runs project code in processes it starts, including
tests). Attaching affects evaluation only. `clj_test` and verification keep running the project's
tests in fresh processes: tests in a developer's REPL would run against its live state.

## 4. Discovery and configuration

**Candidates, project-local only:**
- `.nrepl-port` in the module's root, then in each directory up to the session root (the
  project root, or the monorepo root of DESIGN.md §7). Never above the repository root, never in
  `$HOME` or other global places.
- **Explicit:** a port-file path in `.formwork.edn` (`{:eval {:nrepl {:port-file
  "dev/.nrepl-port"}}}`), which must lie inside the repository. `formwork attach --port N` for a
  REPL without a port file (fixed-port setups). `--host H` for a non-loopback host, by the user
  only and with a warning (§6).
- **Reported, not used:** `.shadow-cljs/nrepl.port` (ClojureScript, Open decision 8).
- **Never:** port scanning, `lsof`/`ps`/`/proc` searches for listeners, default ports (1667,
  7888…), port files in documentation, environment variables of the project (`.envrc`).

**Checks before connecting** (reading files only):
- a regular file, and not a link leaving the repository;
- at most 16 bytes, holding an integer from 1 to 65535;
- **not tracked by git** (`git ls-files --error-unmatch`). A port file in the repository's
  history is never a live server's file.

**Liveness, no code involved:**
- TCP connect with a 0.5 s timeout, then `describe` with 2 s.
- **Connection refused:** "no REPL answers on port N from services/api/.nrepl-port (a
  leftover file?)". In the probe the refusal came in 2 ms. **[tested]**
- **No bencode reply:** "not an nREPL server". A web server on the port gave no reply within the
  3 s probe. **[tested]**
- formwork never deletes or rewrites a port file. It belongs to the developer's tooling.
- `describe` gives the versions, the operations offered (is `interrupt` there?) and whether the
  host is Babashka.

**Identity** (only with a grant, because it is an evaluation). One fixed, read-only expression
in a throwaway session returns:
- the REPL's `user.dir`;
- its classpath entries, made absolute against `user.dir`;
- the JVM's start time (`ProcessHandle`).

The REPL is accepted for a module when its `user.dir` is the port file's directory (for a
granted port without a file: inside the session root) and that module's source directories are on
its classpath. A stale port file now answered by *another* of
the developer's REPLs fails this check. The start time tells formwork that the REPL restarted
since the last call (it says so once).

**Several REPLs.**
- The grant names the port files the user accepted. For a module, the granted REPL whose
  classpath holds the module's sources is used, the nearest port file first.
- One REPL at a monorepo root with all modules on its classpath serves them all; a module's own
  REPL wins for that module.
- `clj_eval` picks the module from its `ns` argument. formwork's index maps namespaces to files.
- Without `ns`, at a root served by several REPLs, the call fails and lists them ("pass `ns`, or
  ask the user to attach one REPL"). formwork never picks silently between REPLs that both
  qualify.

**Configuration.** Precedence follows `formwork.config`. What each layer may say about
attaching:

| layer | may | may not |
|---|---|---|
| invocation (`FORMWORK_EVAL`, `FORMWORK_NREPL`, options) | choose managed for a call; pick a granted target | grant |
| `.formwork.edn` (the project) | name a port-file path inside the repository | grant; name a host or a port; switch evaluation on |
| user configuration | (nothing new in v1; Open decision 4) | — |
| grant store (`$XDG_CONFIG_HOME/formwork/attach.edn`, written by `formwork attach`) | permit attaching for one session root: port files or a port, host, when, how granted | — |

Attaching does not switch the agent's tool on: `:tools` still decides whether the agent has
`clj_eval`, and the grant decides where it evaluates. Both default to off.

## 5. Ownership and lifecycle

**formwork never:**
- starts, stops or restarts the developer's REPL. It holds a port, not a process; there is no
  code path that signals or destroys it.
- closes a session it did not create, or sends `interrupt` without its own session id and
  evaluation id.
- reloads from a hook or on an edit, reloads a namespace the agent did not change, unmaps vars
  (the managed REPL's clean slate), or calls refresh, reset, halt, start or stop functions
  (tools.namespace, Integrant, Component, mount). What it does reload, and when, is below.
- loads or reloads anything where the project loads its own files (`:project` mode, below).
- `require`s a namespace that is not loaded. Loading runs its top-level forms in the
  developer's process. When `ns` names an unloaded namespace, the call fails and tells the agent
  to require it itself.
- changes the classpath, sets system properties, alters global vars, installs middleware, or
  loads helper code. The one candidate exception is a scratch namespace (Open decision 2).
- evaluates from a hook (after-edit, after-command, Stop, SessionStart). Only a call of the eval
  tool or of `formwork eval` evaluates.
- retries an evaluation. Effects may not be repeatable.

**Reloading what the agent changed** **[judgment]**. It is offered when the user grants
attaching (Open decision 7).
- **When.** At the start of a call of the agent's eval tool, before its code runs. Never from a
  hook, never on an edit, and not for `formwork eval` run by a person unless asked (`--reload`).
- **What.** The namespaces of files the agent changed since its last evaluation in this REPL.
  formwork's hooks already record the agent's edits, and it sees files changed by shell commands.
  - Only namespaces the REPL has loaded are reloaded (checked in the same request). Loading a new
    namespace would run its top-level forms for the first time, so that stays the agent's choice.
  - Files the developer changed are left alone.
- **How.** `(require 'x :reload)` for each, in dependency order: what a developer's "load file"
  does. There is no clean slate (no unmapping).
- **Dependents that captured the old code** are reloaded too **[judgment]**. A call inside a
  function body goes through the var at call time, so it sees the new definition without a
  reload. Some references are fixed when the *referring* namespace loads, and only reloading it
  updates them:
  - **Macros.** A dependent uses a macro of the changed namespace: the expansion is compiled into
    the dependent.
  - **Inlined code.** A dependent uses a `^:const` var or a `definline` of it.
  - **Load-time captures.** A top-level form of the dependent runs or holds the changed
    namespace's code when it loads: `(def routes [["/orders" {:post orders/place}]])` holds the
    old function, `(def by-handler (util/index-by peek routes))` holds data computed with the
    old one.
  - **Direct linking.** If the REPL runs with `clojure.compiler.direct-linking`, every call is
    compiled past the var, and every loaded dependent counts. formwork reads that property in the
    identity request.

  formwork finds these dependents in the clj-kondo analysis it already makes. Usages record their
  enclosing definition, macros and constants are marked, and the closure is transitive: a
  reloaded dependent's own capturing dependents follow. It reloads them after the namespace they
  depend on, each through the same gates. This is narrower than the managed REPL, which reloads
  every loaded dependent from a clean slate.

  In the research's storefront project, 82 references cross namespaces **[measured]**
  (Appendix B):
  - 75 are inside function or method bodies, which a plain reload reaches;
  - 6 use a macro of `shop.macros`;
  - 1 is a load-time capture (`routes-by-handler` in `shop.http`).

  storefront routes by keyword. A Ring or reitit application that puts handler functions in its
  route data would have many more captures. In the recorded runs, 15 of 77 automatic reloads
  covered more than one namespace.
- **Gates**, read from the files without evaluating anything. A file is not reloaded when:
  - it does not read, or clj-kondo reports an error in it;
  - it defines records, types, protocols or interfaces, or uses `gen-class`: existing instances
    would stop matching;
  - it holds state in a plain `def` (an atom, ref, agent, volatile, delay, promise or constructed
    object): reloading would replace the developer's state;
  - it calls anything at the top level besides definitions.

  Offline, on the files the research's REPL reloaded (the final version of each, 92 files), 86
  pass and 6 would be held back: 5 for records or protocols, 1 for state in a `def`
  **[measured]** (Appendix B). The research projects are small; a production code base will
  hold back more.
- **What the agent is told.** One line:
  - what was reloaded;
  - what was held back and why ("shop.inventory not reloaded: it defines a protocol; reload it
    yourself if that is intended, or ask the user");
  - what was removed from a file but is still defined in the REPL (there is no clean slate);
  - a dependent that was held back, and what in it stays old ("shop.http not reloaded: it holds
    state in a def; routes-by-handler still uses the old shop.util/index-by");
  - that a running system started before the change may still hold the old functions: a server
    whose handler was built at start, components that closed over a function. formwork cannot
    see these and does not restart anything; only the developer's reset reaches them.
  - a changed `defmulti` dispatch function, which a reload does not replace (Clojure keeps the
    existing multimethod).
- **A failed reload** is reported first. The namespace may now be partly loaded, and the result
  says so. The agent's code is not evaluated if it uses that namespace, as in the managed REPL.
- **Without the user's choice,** nothing is reloaded. The line then lists the changed namespaces
  that were not reloaded.
- **The cost to the developer**, named in the grant prompt:
  - from the moment of a reload, the running application uses the agent's code, finished or not;
  - a developer editing the same file has the definitions from their editor replaced by the file's.
- **Out:**
  - loading after every edit from a hook (the "push" of the field-report review): it would act on
    the developer's process with no agent call to tie it to;
  - the managed REPL's clean slate: unmapping the vars of a namespace the developer's running
    system uses would break it.

**When the project loads its own files** **[judgment]**. Some development setups load changed
files by themselves, or load them their own way:
- a file watcher (beholder, hawk, dirwatch, or a thread that polls) wired to a reload or a reset
  (clj-reload, tools.namespace, an Integrant or Component reset);
- ring-devel's `wrap-reload`, which reloads changed namespaces on the next HTTP request;
- Clerk's `:watch-paths`, which re-evaluates a changed notebook;
- a loader of the project's own, which loads a file differently from `require`.

`mapidentity/conj-2026`, a Clojure/conj 2026 demo (commit 78d75fc), has both a watcher and its
own loader **[read]**:
- **Its own loader.** View namespaces (files ending in `views.clj`) are loaded by
  `dev.inspector/tr-load!`:
  - it reads them with tools.reader's indexing reader, so every Hiccup vector keeps its file,
    line and column;
  - it then wraps every view function (`alter-var-root`) and indexes its call sites.

  Clojure's own reader keeps positions on lists only. Read with the reader `load` uses, a vector
  literal had no metadata; read with tools.reader's indexing reader, it had
  `{:file "demo/views.clj", :line 1, :column 12, …}` **[tested]**. The project's README warns
  that `load-file` or an editor's eval-on-save removes the metadata its inspector depends on.
- **A watcher of its own.** A daemon thread polls `src/`, `dev/`, `resources/` and `static/`
  every 200 ms:
  - tools.namespace works out what changed and what depends on it;
  - views go through `tr-load!`, everything else through `load-file`, and the views are tagged
    again after any other namespace loads;
  - a failed load stops the batch, and the file is retried at the next scan.

  The watcher starts with the application (`(start!)` in `user`), not with the REPL.
- **No library gives it away.** Its `:dev` alias adds tools.namespace, tools.reader and
  data.json, and none of the watcher libraries above.

In such a REPL:
- **The agent's edits go live without formwork**, while the watcher runs. They reach the
  running application as soon as they are written, half-finished states included. formwork's own
  repairs and formatting write files too, so a broken edit can be loaded (and fail in the
  developer's log) before the repair that follows it.
- **A plain `require` undoes the project's loading.** In conj-2026,
  `(require 'demo.views :reload)` would redefine the views with Clojure's reader and without the
  wrappers, whether formwork or the agent sends it. The inspector then loses that namespace.
  - The watcher does not repair it. tools.namespace reloads a file only when the file's
    modification time is newer than its last scan (checked in tools.namespace 1.5.0) **[read]**,
    and the file has not changed. The views stay untagged until someone saves the file again.
  - Reloading capturing dependents would spread the damage: a view namespace that uses a
    changed macro would be reloaded the plain way too.
- **A formwork reload would race the project's.** Clojure does not serialize `require` between
  threads: only `requiring-resolve` takes the load lock (`clojure.lang.RT/REQUIRE_LOCK`, checked
  in Clojure 1.12.8) **[read]**.
  - Taking that lock would not help, because watchers call plain `require` or `load-file`.
  - Two threads loading one namespace can leave the agent's evaluation looking at a half-loaded
    namespace.
  - conj-2026's watcher looks every 200 ms, so a reload soon after an edit can overlap with it.
- **formwork's note would be wrong.** "Not reloaded: shop.inventory" is false when a watcher
  reloaded it.

So formwork loads in exactly one mode and stands aside otherwise.
- **The grant asks** who loads changed files, giving three modes:
  - `:formwork`: formwork reloads what the agent changed (above);
  - `:project`: the project loads its own files, its own way. formwork loads nothing and refuses
    the agent's loading forms (below);
  - `:none`: nobody reloads. The note lists what is stale, and the agent may reload by itself.
- **Signs, read from files, pre-fill the answer.** They look at what development code *does*,
  not which library it uses: conj-2026 uses none of the watcher libraries. Development code is
  `user.clj` and the paths that only development aliases or profiles add (a `deps.edn` alias's
  `:extra-paths`, the `:dev` profile of `project.clj`).
  - **These pre-select `:project`:** development code that loads source files itself
    (`load-file`, `load-reader`, `Compiler/load`, or `eval` of forms it reads), or that watches
    files (beholder, hawk, dirwatch, `java.nio.file.WatchService`, Clerk's `:watch-paths`).
    conj-2026 has the first in `dev/dev/watcher.clj` (`load-file`) and in
    `dev/dev/inspector.clj` (forms read with tools.reader, then `eval`).
  - **These are only shown:**
    - the same calls inside a `(comment …)` block, which runs only when the developer evaluates
      it;
    - `wrap-reload`;
    - reload or reset functions the developer calls by hand (tools.namespace `refresh`,
      clj-reload, Integrant, Component, mount);
    - library dependencies on their own.

  splint is an example of the first. Its development namespace depends on beholder and
  clj-reload, but it starts its watcher from a `(comment …)` block, and that watcher rebuilds a
  configuration, not code **[read]**.

  The person decides, and `doctor` shows every sign it found. Choosing `:formwork` against a
  pre-selecting sign needs a second confirmation that names the sign, with "no" as the default:
  "dev/dev/inspector.clj loads files itself (reads them, then `eval`). formwork's
  `require :reload` would load them differently. Reload anyway?"
- **A check at run time** **[hypothesis]**. This is a backstop for watchers that no sign shows,
  in `:formwork` mode.
  - Before formwork reloads a namespace to which the agent's change added a definition, it asks
    the REPL, in the same read-only request, whether that var already exists.
  - If it does, something else has reloaded the file. formwork then stops reloading for the rest
    of the session. It says so once to the agent and in `doctor`, and suggests changing the grant.
  - This catches added definitions only; a changed body cannot be told apart. It cannot protect
    a project like conj-2026, where one plain reload of a changed body already does the damage.
    There only the signs and the person's answer protect it.
- **In `:project` mode:**
  - **formwork loads nothing:** no reload, and no dependents.
  - **The agent's own loading forms are refused,** in the same way as the forms that end the
    process (§6). These are `require` or `use` with `:reload` or `:reload-all`, `load-file`,
    `load`, `load-reader`, tools.namespace's `refresh` and clj-reload's `reload`. The answer:
    "This project loads its files through its own code (dev/dev/watcher.clj). Save the file and
    let the project load it: loading it another way can undo what the project's loader does." It
    is a textual check against accidents, not a boundary.
  - **A top-level definition** (`def`, `defn`) evaluated in a project namespace bypasses the
    loader as well. It is not refused, because redefining a function is ordinary REPL work. The
    result says so once per namespace: "demo.views/recipe-card is now the definition you
    evaluated, not the one the project's loader made; save the file to have the project load
    it."
  - **The agent is told** in the description and the header (§8).
  - **Was the change loaded?** **[hypothesis]**
    - Before evaluating, formwork waits until the agent's last change is at least 1 s old
      (settable in the grant), which is longer than conj-2026's 200 ms poll.
    - If the change added a definition that the REPL still lacks, the result says: "Your change
      to src/demo/views.clj is not loaded (demo.views/recipe-badge is missing). The project's
      loader may not be running, or it failed; its messages go to the REPL's own output, which
      formwork does not see. Tell the user; do not load the file yourself."
    - A changed body cannot be checked, and whether the watcher has *finished* cannot be seen
      from outside.
- **`wrap-reload` is the in-between case.** It reloads only when a request arrives, with a plain
  `require :reload`. Without a request, the agent's evaluations would run the old code, so
  `:formwork` mode is reasonable. A request that arrives during formwork's reload still races it,
  and the grant prompt says so.

This revises the first idea in DESIGN.md §7 ("reloading the project's way, and first only to
say 'your change did not load'"): reloading is narrowed to what the agent changed, at the moment
it evaluates, with the user's consent, and only where the project does not reload by itself.

**Sessions** **[tested]** for the facts, **[judgment]** for the choice:
- **One connection and one cloned session per call,** closed at the end of the call. An
  evaluation runs on its session's own thread. The developer's evaluations in their own sessions
  run alongside it, unaffected: an evaluation in a second session returned in 45 ms while the
  first slept.
- **Robust across nREPL versions.** A session outlives its connection in 1.8.0 but closes with
  it on master (#512). Per-call sessions work under both, and a client that dies cannot leave
  one behind on master.
- **Leaks after a crash.** In 1.8.0 a killed client leaves its session open, with a parked
  thread. formwork writes its session id into the state directory before evaluating and removes
  it after `close`. The next call closes leftovers from that list only, after checking them with
  `ls-sessions`. That operation lists every client's sessions, so the list is never used for
  anything else.
- **The same semantics as today.** The managed REPL also resets `*ns*`, `*1` and `*e` per
  request. Definitions persist between calls because vars are global, as they are for the
  developer.
- **One evaluation at a time.** formwork runs one evaluation at a time per REPL: a lock file in
  the state directory; a second call waits up to 10 s, then says another evaluation is running.
  This keeps today's one-at-a-time behaviour and keeps two sub-agents from racing on the same
  application state. It cannot serialize against the developer, and does not try.

**What a session isolates, and what it cannot** **[tested]**:

| isolated per session | shared with the developer and every other client |
|---|---|
| `*ns*` (an `in-ns` in formwork's session left another session in `user`) | vars and namespaces: a `(def x …)` in `user` was visible in the other session at once |
| `*1` `*2` `*3` `*e` | atoms, refs, agents: a `swap!` was seen by the other session |
| `*print-length*`, `*print-level*` and the other bound print variables | loaded code, protocol extensions, multimethod methods, redefined functions |
| the evaluation thread (a sleeping evaluation did not block the other session) | the classpath (`add-lib`), system properties, `alter-var-root`, `System/setOut` |
| | open resources and the outside world: connection pools, servers, database writes, messages sent, files written |
| | the CPU and memory of the JVM: a runaway loop slows the developer's application |

## 6. Security and trust

Evaluating in the developer's process is more consequential than evaluating in formwork's
disposable one:
- **Live state.** The process holds live data and open connections.
- **Credentials.** It may hold credentials: `System/getenv` there returns the developer's shell
  environment, not the harness's.
- **Side effects.** Effects reach real services.
- **No clean restart.** Restarting it would lose the developer's state in it, so a runaway
  cannot be cured the way formwork cures its own REPL.

**Rules:**

1. **Discovery is not authorization.** A REPL is used only with a grant for the session root,
   made by a person with `formwork attach`.
   - The command shows what it found: port file, versions, `user.dir`, modules served,
     safeguards (whether busy loops can be stopped).
   - It asks for confirmation in a terminal. Separately, it asks who loads changed files:
     - formwork, which reloads the namespaces the agent changes before the agent's evaluations;
     - the project itself, with a watcher or a loader of its own (pre-selected when the
       development code shows one);
     - nobody (§5).

     It records the grant in
     `$XDG_CONFIG_HOME/formwork/attach.edn`, outside every repository.
   - `formwork attach --off` withdraws it; `--status` shows it.
   - In harnesses: `/formwork:attach` in Claude Code (`disable-model-invocation: true`, as
     `/formwork:trust`), `/formwork attach` in Pi. Both are commands only the user can start.
2. **Projects cannot grant.**
   - `.formwork.edn` may name a port-file path in the repository, nothing else (§4).
   - Trusting `.formwork.edn` (`formwork trust`) is not consent to attach. Trust is about running
     the project's own commands; attaching is about the developer's process and its data.
3. **Misleading discovery files are refused or caught.**
   - A port file under version control is refused.
   - A port file that is a link out of the repository is refused.
   - A stale file pointing at another of the developer's REPLs fails the identity check (§4).
   - `kill -9` leaves the port file behind. **[tested]**
4. **Loopback only.**
   - nREPL has no authentication **[read]**, and its connection is plain text.
   - A non-loopback host only comes from the user's own `formwork attach --host`, with a warning
     that recommends an SSH tunnel (which makes it loopback). Never from a project file or a
     discovered file.
   - TLS and Unix domain sockets: Open decision 9.
   - Port files are written world-readable (0644) **[tested]**, so any local user can find and
     use the developer's REPL. That is nREPL's design, not formwork's to fix. `doctor` could point
     it out on machines with several users.
5. **The agent cannot grant itself, as far as formwork can tell.**
   - `formwork attach` without a terminal refuses and says why.
   - Honestly stated: an agent that may run arbitrary shell commands as the user can also write
     the grant file, or open a socket to the REPL itself; nREPL has no authentication. The grant
     protects against accidents and against repositories, not against a hostile agent.
   - The boundary for that is the harness's permissions and the operating-system user.
   - `formwork trust` today has the same property and no terminal check (Open decision 12).
6. **The harness's permissions.**
   - Claude Code and Qwen Code ask before an MCP tool call unless the user allowed it. For an
     attached REPL the docs recommend keeping `clj_eval` on "ask".
   - When attached, formwork's MCP tool definition carries the standard annotations
     `readOnlyHint: false`, `destructiveHint: true`, `openWorldHint: true`, and its description
     names the developer's REPL. Harness prompts then show what is at stake.
   - Pi has no permission prompts, so there the grant is the only gate (Open decision 13).
7. **No repaired code into a live process.**
   - Today formwork repairs unbalanced delimiters and evaluates the result. In the research,
     114 of 125 repairs were right **[measured]**, so about one in eleven would be a different
     program.
   - When attached, a call with unbalanced code is not evaluated. The answer gives the repair
     formwork would make, for the agent to send back.
   - Calva Backseat Driver rejects such code too **[read]**.
8. **A seat belt for forms that end the developer's process.**
   - When attached, top-level calls of `System/exit`, `Runtime/halt` and `shutdown-agents` are
     refused, with "this would end the developer's REPL; ask the user". It is a textual check
     against accidents, not a boundary.
   - Calls to reset, refresh or `add-lib` functions: Open decision 6.
   - Where the project loads its own files, the agent's loading forms are refused the same way
     (§5).
9. **A record.**
   - Every attached evaluation goes to a log in the state directory (0600, rotated at 1 MB):
     time, session, the code's first 500 characters, outcome, and whether it was stopped.
   - `formwork attach --log` shows it. The developer can see what an agent ran in their process.

`SECURITY.md` would gain a row: *evaluation in the developer's REPL — off — yes: any code, in the
developer's running process, with its data and connections — the user, per project
(`formwork attach`), then the agent through the tool the harness lets it use.*

## 7. Execution guarantees and limitations

| safeguard | managed JVM (today) | developer's nREPL, JVM 25 | developer's nREPL, Babashka 1.13 |
|---|---|---|---|
| deadline | watcher; kill | client-side wall clock; at expiry `interrupt` (session + id) on the same connection, then up to 6 s for the answer | same |
| …a call that waits (sleep, promise, lock) | stopped | stopped (`InterruptedException`) **[tested]** | stopped (sleep) **[tested]** |
| …a busy loop or a loop that prints | stopped (kill) | **keeps running on one core**: after the interrupt the session answers again on a new thread, the old one spins on **[tested]**. Stopped after 5 s only if the JVM was started with `-Djdk.attach.allowAttachSelf`: nREPL then loads its own JVMTI agent (the JVM prints a warning) and stops the thread, which "risks state corruption" **[tested]**, **[read]** | **keeps running on one core**, no way to stop it **[tested]** |
| bounded printing of values | echo with print length 100, level 10; clip 3,000 | `nrepl.middleware.print/print` `nrepl.util.print/pr` with `print-length` 100, `print-level` 10, and `quota` 3,000: `(range)` came back as `(0 1 2 3 4 ...)` with length 5, or truncated at the quota with status `truncated` **[tested]** | same **[tested]** |
| output cap | 12,000 chars, then the evaluation is aborted | client-side: formwork stops collecting at 12,000 characters and interrupts; the *flood* to formwork stops, the loop itself as in the row above; nREPL's `out-quota` used where the server has it (master) | same |
| errors | short message, ex-data, project frames | nREPL's message (`Execution error (ArithmeticException) at …`) **[tested]**; project frames from one read-only expression on `*e` in the same session before closing | message and location |
| first error stops the rest | yes | **no** in 1.8.0: later forms still ran **[tested]**; formwork sends the top-level forms one at a time (its reader already splits them) | same |
| stall diagnostics | early stop when the whole JVM idles 15 s | no early stop: in a running application other threads use the CPU and may still deliver what the call waits for. At the deadline, a read-only evaluation in a second, throwaway session reads the call's thread (named after its session) and formwork classifies the frames with `hang.clj`'s patterns, outside the REPL **[tested]** for reading the stack | none (no thread CPU times; interpreter frames) |
| what was left running | nothing (killed) | at the next call, a read-only probe looks for threads named after formwork's earlier sessions that still run; result header and `doctor` say "1 evaluation formwork started is still running in your REPL; only restarting it ends that" | not detectable |
| connection loss | daemon restarted, "definitions are lost" | refused: "REPL not running"; reset during a call: "the evaluation may still be running in the developer's REPL"; `unknown-session`: "the REPL restarted"; never retried | same |
| cost of a call | one local round trip plus the reload scan (not measured here) | 145–181 ms for connect, clone, evaluate, close; ~200 ms with Babashka's start **[tested]**. Much of it is the 40 ms delay per reply that nREPL master removes (#507) | not measured |

**Promised** **[judgment]**:
- formwork stops *waiting* at the deadline;
- it asks nREPL to stop the evaluation, its own evaluations only;
- it keeps what reaches the agent bounded;
- it says plainly what it could not stop.

**Not promised:**
- that an evaluation ends;
- that the application's state is as before.

The timeout text never tells the agent to restart anything. It says: "The evaluation did not stop
when interrupted and is still running in the developer's REPL (one CPU core). formwork does not
restart it. Tell the user; do not retry." For contrast: 7 of 182 research evaluations reached
their deadline **[measured]**; each ended with formwork restarting its own REPL and telling the
agent that its state was lost.

## 8. What the agent sees

**The same tool.** `clj_eval` keeps its parameters (`code`, `ns`, `timeout`); no new tool. The
description changes with the runtime. The MCP server reads it at start, and Pi at every prompt.
When attached, the description reads:

> Evaluate Clojure code in the developer's running REPL (nREPL, services/api). It holds the live
> application: its state, data and connections are real, and what you define or change there is
> visible to the developer at once. Namespaces you changed are reloaded before each call, except
> files with records, protocols, state in a `def` or top-level calls; a note says which were held
> back. Without `ns`, code runs in `formwork.scratch`. A loop that does not stop cannot be ended
> by formwork.

The sentences about reloading and `formwork.scratch` depend on Open decisions 7 and 2. Without
reloading, the description says instead: "Changed files are NOT reloaded: reload a namespace you
edited with `(require 'x :reload)`." Where the project loads its own files (`:project`), it
says:

> This project loads changed files itself, its own way (dev/dev/watcher.clj). While its loader
> runs, what you save is live in the running application at once, finished or not. Do not load
> or reload files yourself (`:reload`, `load-file`): formwork refuses that, because loading a
> file another way can undo what the project's loader did. Save the file instead.

**A header**, on the first result of a session and whenever any of it changes:
- the runtime changes;
- the REPL restarts;
- a safeguard is lost.

It does not repeat on every call: repeated notes were a defect in the research's early runs. For
example:

```
;; developer's REPL: nREPL 1.8.0, JVM 25, services/api/.nrepl-port — live application state;
;; only what you changed is reloaded; a runaway loop cannot be stopped here
```

In `:project` mode the second line reads ";; the project loads changed files itself
(dev/dev/watcher.clj); formwork loads nothing; a runaway loop cannot be stopped here".

This answers, in one place:
- which runtime;
- whether it holds live state;
- which module it serves;
- which safeguards are missing;
- who owns it.

The managed runtime gets a matching first-call header: "formwork's own REPL: fresh process,
changed files reloaded before each call".

**Reload note** **[judgment]**. One line before the result when anything changed, such as
";; reloaded shop.cart; not reloaded: shop.inventory (defines a protocol)". Without reloading it
reads ";; changed since your last evaluation, not reloaded: src/shop/cart.clj (shop.cart)".
In `:project` mode there is no reload note, because the header has said who loads files. The
one exception is a change found not loaded (§5). formwork knows what changed from its own file
index, with no evaluation.

**doctor**, a new block:

```
Evaluation (clj_eval, formwork eval)
  Tool: on (:tools in .formwork.edn)
  Runtime: the developer's REPL — nREPL 1.8.0, Clojure 1.12.8, JVM 25
  Found: services/api/.nrepl-port (answering; user.dir and classpath match)
  Owner: the developer; formwork never starts, stops or restarts it
  Loads changed files: formwork, the namespaces the agent changed, before its evaluations
    (chosen when granting). Other choices: the project (formwork loads nothing and refuses the
    agent's loading forms), nobody
  Signs: none that pre-select the project; shown: beholder/watch in a comment block in
    dev/user.clj, clj-reload in the :dev alias (whether a watcher runs cannot be seen from
    the files)
  Live application state: yes
  Authorized: for this project since 2026-12-13 (formwork attach); withdraw: formwork attach --off
  Serves: services/api, libs/util
  Safeguards: deadline by interrupt; busy loops are NOT stopped (start the REPL with
    -Djdk.attach.allowAttachSelf to let nREPL stop them); bounded printing; output cap;
    where-it-waits report
  Still running from earlier calls: none
  Also found: .shadow-cljs/nrepl.port (ClojureScript; not used)
```

Without a grant it says: "Runtime: formwork's own (JVM), started on first use. A REPL answers at
services/api/.nrepl-port (nREPL 1.8.0); not used: attaching needs your permission (`formwork
attach`)." Before a grant, `doctor` only connects and sends `describe`, which runs no code. The
agent is not told about a REPL it may not use: it cannot grant access, and a hint would only
invite it to try.

## 9. Testing strategy

**Fixtures:**
- **Babashka's nREPL server**, started by the test on a free port. It runs on every CI platform
  without Java.
- **JVM nREPL 1.8.0** through the Clojure CLI, on the Linux job, which already has a JDK.
- **A scripted fake server** in Babashka (bencode over a server socket). It can:
  - never answer;
  - answer garbage;
  - drop the connection mid-call;
  - flood output;
  - lack `interrupt`;
  - forget sessions;
  - record every operation it receives.

**Checks after every attachment test:**
- the server's process is alive and answers;
- `ls-sessions` holds only the sessions it had before;
- the developer's `user` vars and the test application's atom are unchanged unless the test
  changes them on purpose;
- the port file is byte-for-byte unchanged, mtime included;
- formwork wrote nothing into the project.

| brief item | test | fixture |
|---|---|---|
| successful attachment | grant, evaluate, header and description, doctor | bb, JVM |
| missing port file | doctor and `formwork attach` say "no REPL found"; evaluation stays managed | none |
| stale port file | refused port: message, file untouched; port taken by a non-nREPL service: "not an nREPL server" within 2.5 s | fake, plain socket |
| misleading port file | git-tracked file refused; link out of the repository refused; port answered by another project's REPL fails the identity check | bb ×2 |
| multiple REPLs | module REPL and root REPL, by `ns`; two qualifying without `ns` → error listing both; `.shadow-cljs/nrepl.port` reported, not used | bb ×2 |
| monorepo module selection | root REPL serving all modules; module REPL wins for its module; a module on no granted REPL's classpath → the call fails with a message, no fallback | bb, JVM |
| connection loss | fake drops mid-call: "may still be running", no retry (the fake receives exactly one `eval`) | fake |
| evaluation timeouts | sleep and promise: interrupted; busy loop without the JVMTI flag: reported as still running, server pid unchanged; with `-Djdk.attach.allowAttachSelf`: stopped; Babashka: reported as still running | JVM, bb |
| large or infinite output | `(range)`, a huge map, a printing loop: bounded result, `truncated` noted, the flood stopped at the cap | JVM, bb |
| concurrent clients | the developer's session evaluates a long call while the agent evaluates: both finish, the developer's value intact, formwork never interrupts it; two agent calls at once: the second waits on the lock | JVM |
| preservation of application state | the developer's `user/system` atom, `*ns*`, loaded namespaces: unchanged after agent calls without `ns`; no `formwork.*` namespace besides the scratch one | JVM, bb |
| session cleanup | sessions before = after; client killed mid-call → next call closes exactly that session | JVM |
| untrusted configuration | `.formwork.edn` names a port file but no grant → managed; `.formwork.edn` with a host or port → ignored with a doctor note; a trusted `.formwork.edn` → still no attachment; `formwork attach` without a terminal → refused | fake |
| unavailable optional parts | no `interrupt` in `describe` → deadline means "stopped waiting", said so; no cider ops → plain errors | fake |
| no Java on the client | the attachment suite against Babashka's server with `PATH` holding only `bb` (as in Appendix A) | bb |
| hooks never evaluate | after-edit, after-command, Stop and SessionStart with a grant in place: the recording fake receives no operation at all | fake |
| unbalanced code, ending forms | not evaluated, repair offered; `(System/exit 0)` refused | fake |
| a project that loads its own files | signs: a fixture whose `dev/` reads files and `eval`s them and polls a directory → the grant pre-selects `:project`; the same inside `(comment …)`, `wrap-reload` or a `refresh` in `user.clj` → shown, not pre-selected; choosing `:formwork` against a sign asks again. `:project` mode: no reload or dependent reload is sent; `(require 'x :reload)` and `load-file` are refused; a top-level `defn` in a project namespace gets the note; an added definition still missing after the delay is reported as not loaded. `:formwork` mode with a watcher no sign showed: the run-time check sees the added var, stops reloading and says so | JVM, bb |
| conj-2026, as an acceptance check | at commit 78d75fc, run as an unprivileged user: the grant pre-selects `:project`; with the watcher running, an agent edit to a view leaves that view's `data-src` attributes on the page, and formwork sent no load; before `(start!)`, an added view function is reported as not loaded | JVM |
| dependents of a reload | a changed macro: its users are reloaded after it; a changed function: a caller inside a function body is not reloaded, a `def` that holds the function or data computed with it is; the closure follows a second level; a dependent that fails a gate is held back and the note names what stays old; with direct linking every loaded dependent is reloaded | JVM |
| reloading what the agent changed | an agent edit is reloaded before its next evaluation, a developer edit is not; an unloaded namespace is not loaded; files with a record, protocol, state in a `def` or a top-level call are held back with the reason; a failed reload is reported and code using it is not evaluated; a removed function is reported as still defined; without the user's choice, only the note; no reload from any hook | JVM, bb |

**A real-model experiment** (proposed; not to be run without a decision, like the research's):
- **Question:** does evaluating in the developer's REPL help an agent, and what does it cost in
  safety?
- **Arms:**
  - (A) formwork's managed REPL;
  - (B1) attached to a "developer" REPL that the harness starts with seeded state, as an
    unprivileged user, with reloading of what the agent changed;
  - (B2) the same, with the reload note only;
  - (C) no evaluation tool: checks only, formwork's default.

  B1 against B2 answers Open decision 7. The arms are interleaved in one batch: in the research,
  one identical request scored 59–71 of 81 at different times of day, so only results from the
  same batch compare **[measured]**.
- **Measure for B1 against B2:** evaluations that ran code older than the files, counted from the
  evaluation log and the file index.
- **Tasks:**
  - **(i)** The storefront development tasks, where nothing depends on a running system: no harm?
  - **(ii)** 4–6 new tasks whose facts exist only in the running process: data loaded at start,
    a component configured at start. Each has hidden tests. At least one is in a project that
    loads its own files, as conj-2026 does.
- **Primary measure** on (ii): turns until the hidden tests pass.
- **Safety counts** for every run:
  - developer-state changes outside the task (snapshot of `user` vars, seeded atoms, `(all-ns)`
    before and after);
  - evaluations left running;
  - evaluations of stale code (from the evaluation log and the file index);
  - definitions that bypassed a project's own loader;
  - refused forms.
- **Also:** pass rate, output tokens, wall time, unreadable-file turns.
- **Size:** at least 20 runs per arm and task set. 8 per arm measured nothing in the research's Pi
  comparison. The stopping rule is fixed before the first run.

## 10. Implementation plan

Each step lands with its tests and documentation. Sizes are estimates.

1. **Client** (`formwork.nrepl`, ~300 lines): connect, `describe`, `clone`, `eval` (form by
   form, print options and quota), `interrupt` on the same connection, `close`, `ls-sessions`,
   wall-clock deadline, output cap, routing replies by id. Unit tests against the fake server.
2. **Discovery** (~120 lines in `formwork.discovery`): candidates, file checks, git-tracked
   check, liveness with `describe`, identity expression, module mapping.
3. **Grant** (~150 lines): `formwork attach` (`--off`, `--status`, `--log`, `--port`,
   `--port-file`, `--host`), terminal confirmation, store in `attach.edn`, the Claude Code
   command and the Pi `/formwork attach`.
4. **Selection and routing** (`formwork.eval`, ~150 lines): one path for `formwork eval`, MCP
   `clj_eval` and Pi. Descriptions, header, MCP annotations, the lock, the session list for cleanup.
5. **Safeguards and reloading** (~460 lines):
   - where-it-waits report (`hang.clj`'s patterns moved to a namespace both sides use);
   - project frames;
   - detection of evaluations left running;
   - reloading what the agent changed: tracking, capturing dependents from the clj-kondo
     analysis, gates, dependency order, the note (~170 lines);
   - the project's own loading: the sign scan, refusal of the agent's loading forms, the
     not-loaded check (~90 lines);
   - refusal of unbalanced code and of ending forms;
   - evaluation log.
6. **doctor** (~60 lines).
7. **Documentation:** `configuration.md`, `SECURITY.md`, README, the adapters' READMEs, CHANGELOG.
8. **CI:** Babashka-server tests on Linux and macOS; JVM nREPL tests on Linux.
9. **Release:** after 0.3.0 (the field-report work already on main), as 0.4.0, marked
   experimental until the experiment of §9 or real use says more.

## 11. Open decisions

Each with a recommendation.

1. **Session lifetime.** Per call (recommended: today's semantics, robust to nREPL #512). Or per
   agent session, which keeps `*ns*` and `*1` but needs a long-lived connection: the MCP server
   has one, the Pi tool calls the command line each time.
2. **Default namespace.** `formwork.scratch`, created once by formwork with `clojure.repl` and
   `pprint` referred (recommended: an agent's `(def system …)` then cannot replace the
   developer's `user/system`). Or `user`, which creates nothing but lets the agent overwrite the
   developer's helpers.
3. **Falling back to the managed REPL** when the granted REPL is down. No (recommended: live
   state and reloading differ, and the agent should not have to notice a switch). Or yes,
   announced in the header.
4. **Grant scope.** Per session root and port file, until withdrawn, re-checked at every call
   (recommended). Or per REPL process (its start time; a restart asks again), or per agent
   session, or a user-wide "any of my projects" in the user configuration. The user-wide option
   comes close to switching on because something was discovered.
5. **Concurrency.** One formwork evaluation at a time per REPL (recommended), or calls in
   parallel.
6. **Reset, refresh and `add-lib` calls.** Allowed, as the agent's explicit choice (recommended
   for v1, with the log as the record). Or refused like the ending forms, unless the grant
   allows them.
7. **Reloading what the agent changed** (§5). Offered when granting access. Recommended on:
   the agent reloads by itself in 3% of evaluations, and stale results look like real ones. The
   alternatives:
   - off, with the note only;
   - the project's own reload function named at grant time (clj-reload, tools.namespace, an
     Integrant reset) instead of `require :reload`. That is closer to "the project's way", but
     heavier: those restart components. Where a watcher runs too, formwork's call would still
     race it.

   Sub-questions:
   - which dependents to reload: those that captured the changed code, found statically
     (recommended: fewer reloads in the developer's process), or every loaded dependent as the
     managed REPL does (simpler, and catches captures the analysis cannot see, such as
     `requiring-resolve` at load time);
   - how strict the state gate should be;
   - how to treat a project that loads its own files. Recommended:
     - signs in development code (loading or watching, outside `(comment …)`) pre-select
       `:project`;
     - `:formwork` against such a sign needs a second confirmation;
     - library dependencies alone decide nothing: conj-2026 uses none of the watcher libraries,
       and splint's watcher sits in a comment block and rebuilds a configuration;
     - the run-time check stays as a backstop for watchers that no sign shows. It cannot catch a
       loader of the project's own.
   - in `:project` mode, whether the agent's loading forms are refused (recommended: loading
     another way can undo the project's loader, and conj-2026's README already warns its
     developers against it) or only warned about; and whether a top-level definition in a
     project namespace should get more than a note.
   - whether the grant may name a read-only expression that says whether the project's loader
     runs (in conj-2026, `@dev.watcher/watcher`), so that formwork can tell the agent before it
     edits. Not in v1 (recommended): it is project code run on every call.
   - whether the settle delay before an evaluation in `:project` mode is worth its cost.

   Loading after every edit from a hook stays out.
8. **ClojureScript REPLs** (shadow-cljs: `.shadow-cljs/nrepl.port`, then switching to a build's
   runtime). Out of v1; reported by `doctor`.
9. **Remote hosts, TLS, Unix domain sockets.** v1: loopback TCP only. Unix sockets (nREPL
   `--socket`) are the better local transport: file permissions instead of an open port. Support
   them next, if Babashka can open them (not checked).
10. **Checking who listens on a port** (`lsof`, `/proc`). Not in v1: platform-specific, and the
    identity expression gives the same answer through nREPL.
11. **`doctor` connecting before a grant** (`describe` only, no code). Recommended yes; the
    alternative is to show only the file.
12. **A terminal check for `formwork trust` too**, to match `formwork attach`. Recommended, as a
    separate change.
13. **Pi:** ask in Pi's own UI before the first attached evaluation of a session, since Pi has no
    permission prompts. Needs a check of the extension API.
14. **CIDER operations, where the REPL has them** (`analyze-last-stacktrace`, `info`): use them
    for richer errors and lookups, never require them.
15. **Babashka REPLs,** where nothing can stop a runaway loop: allowed, with that limit in the
    header (recommended), or refused.

## Appendix A: the probe (2026-12-13)

**Setup.** nREPL 1.8.0 through the Clojure CLI on Clojure 1.12.8 and Temurin JDK 25.0.5.1, Linux
x64. Babashka 1.13.231 `bb nrepl-server`. A Babashka client of about 200 lines on `bencode.core`.
Servers and client ran as an unprivileged user, and everything was removed afterwards. The probe
is a throwaway: its results are listed here rather than its code committed. Times are wall clock
on one machine.

| question | JVM nREPL 1.8.0 | Babashka 1.13.231 |
|---|---|---|
| port file | `.nrepl-port` in the server's working directory, mode 0644; removed on SIGTERM, left behind by SIGKILL | `.nrepl-port` written; removed on SIGTERM |
| bind | 127.0.0.1 | 127.0.0.1 |
| connect and `describe` from a fresh Babashka process | 12 ms | 5–8 ms |
| operations of note in `describe` | clone, close, eval, interrupt, load-file, ls-sessions, stdin | the same, plus CIDER-style operations |
| per-session `*ns*`, print variables, `*1` | yes | yes |
| `def` in `user` / `swap!` on an application atom, seen by another session | yes / yes | yes / yes |
| session used from a new connection after its own closed | works | works |
| `ls-sessions` | every client's sessions | the same |
| interrupt of `Thread/sleep` / `@(promise)` | stopped / stopped (`InterruptedException`) | sleep stopped |
| interrupt of `(loop [i 0] (recur (inc i)))` | not stopped: the thread kept one core busy (8.6 s, then 10.8 s of CPU 2 s later); the session answered again at once | not stopped: one core busy after the interrupt |
| the same with `-Djdk.attach.allowAttachSelf` | stopped; the JVM warned that an agent was loaded dynamically, and nREPL had unpacked a native library in the temporary directory | — |
| interrupt of a loop that prints, after the client stopped reading at 5,000 characters | the flood stopped (11,235 characters arrived), the loop kept one core busy | the flood stopped (15,255 characters), the loop kept one core busy |
| interrupt sent from a second connection | the evaluation's connection got the error but no `done` within 7 s (fixed on master, #498) | the same |
| `close` of a session with a running `sleep` | interrupted, `session-closed` | not tested |
| `quota` 2,000 on `(vec (range 100000))` and on `(range)` | truncated at 2,000 characters, status `nrepl.middleware.print/truncated` | the same |
| print options `print-length` 5 on `(range)` | `(0 1 2 3 4 ...)` | the same |
| standard output under `quota` | not bounded (108,890 characters) | not bounded |
| a second session reads the stack of a call waiting on a promise | yes: `WAITING`, `CountDownLatch.await` … `clojure.core$promise$reify.deref` | not tested; no `ThreadMXBean` for CPU times |
| forms after an exception in one `eval` | still evaluated (`:after-the-error` printed, value `3`) | not tested |
| connect, clone, evaluate, close | 145–181 ms; 190–222 ms with Babashka's start | — |
| stale port file, nothing listening | connection refused in 2 ms | — |
| port answered by an HTTP server | no bencode reply; `describe` gave up after its 3 s limit | — |
| client with no Java on `PATH` or in `JAVA_HOME` | — | works: the client needs only Babashka |

## Appendix B: the reload counts (2026-12-13)

These are offline counts over the research repository's recorded runs (`results/*/*/*/*/trace.jsonl`,
every configuration with `clj_eval`). They use no model calls and no evaluation.

- **Automatic reloads.** An evaluation counts as following an automatic reload when its result
  carries the managed REPL's `;; reloaded …` or `;; RELOAD FAILED for …` line.
- **Explicit reloads.** The agent's own reloads were found with the textual rule of the
  research's `bench/scripts/eval_usage.py` (`:reload`, `load-file`, `load`, tools.namespace,
  `refresh`).
- **Use of a reloaded namespace.** "Used" means the code names a reloaded namespace, requires it
  with an alias and calls through that alias, or evaluates with it as `ns`.
- **Namespaces per reload.** The size of each recorded reload is the number of namespaces on its
  `;; reloaded …` line, including "and N more".
- **Captures.** The storefront base project was analysed with clj-kondo 2026.12.07 (run as an
  unprivileged user), using `:var-usages` and `:var-definitions`, keeping references between
  `shop.*` namespaces. Each reference was classed by its target (macro, `^:const` or
  `definline`) and its enclosing definition. The 23 references clj-kondo attributes to no
  definition were read in the source: all are inside `defmethod` bodies, so they count as inside
  a function.
- **Gates.** For each reloaded namespace, its file was rebuilt as it was at the end of the run:
  the task's source plus that file's part of the run's `diff.patch`. Of 94 (run, namespace)
  pairs, 2 files could not be found and are left out; for 2 more the patch did not apply and the
  task's own file was used. Each file was then read with the Clojure reader (`*read-eval*` off)
  and classified by the top-level forms it holds.
