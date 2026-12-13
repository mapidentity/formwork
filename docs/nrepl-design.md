# formwork and the project's own nREPL: design

Status: **proposed** (2026-12-13; revised after two reviews the same day). Attaching is not
implemented, and is not part of Step 0 or 0.4.0; it is the next phase. Every default stays as it is: the `clj_eval`
tool is off, and when it is switched on it evaluates in a process formwork starts.

**Policies adopted in the second review** (these are decided; the rest of the document follows
them):
1. **Discovery does not authorize evaluation.** A port file, a `.nrepl-port` or a listener found
   on the machine is never enough (§6, rule 1).
2. **Authorization is explicit and scoped** to the session root, the port file and the runtime
   identity the person was shown (§4).
3. **Authorization is revocable:** `formwork attach --off` withdraws it at once; the next call
   finds no grant.
4. **Seven days at most.** A grant lapses seven days after it was given, however much it is used
   (a maximum lifetime, not an idle timeout), and earlier when withdrawn.
5. **A changed runtime identity invalidates the grant.** It is withdrawn, not suspended, and the
   person is asked again.
6. **No automatic restart following by default.** Following a restart without asking is an
   experimental opt-in, Linux only (`--follow-restarts`, §4, with its limits).
7. **No silent fallback to another runtime**: not to another REPL at the same port, not to the
   managed REPL. A call without a usable grant fails and says why (Open decision 3).
8. **Lifecycle-changing operations need a separate, explicit authorization**, given and
   withdrawn on its own (`formwork attach --allow-lifecycle`, `--allow-lifecycle off`), never by
   a project file (§5).
9. **Attached evaluation is never described as read-only** (§5).
10. **Separate agent namespaces do not isolate application state** (§5).
11. **formwork never terminates a developer-owned JVM**, nor signals or restarts it (§7).
12. **When the runtime identity cannot be established reliably, approval is renewed:** a process
    whose identity rests only on what it says about itself (macOS, a tunnel, a server that does
    not evaluate the identity expression) is used only with a grant made for that very process,
    and any change asks again (§4).

**Revised after review:**
- The project-side half that needs no connection, load reports and pointing ("Step 0"), is
  designed anew and implemented on its own: [loop-design.md](loop-design.md),
  [loop-protocol.md](loop-protocol.md). §5's description of it is replaced by a summary.
- Discovery never authorizes, and a grant is tied to a runtime identity that is checked at every
  call and renewed when the runtime changes (§4, §6).
- Loopback only; remote REPLs through a tunnel the developer sets up (§6).
- Lifecycle operations (refresh, reset, dependency changes) need the developer's authorization;
  this reverses the earlier recommendation of Open decision 6 (§5).
- A scratch namespace per agent session, with its lifecycle and cleanup, and what it does not
  isolate (§5).
- What a deadline or interrupt can and cannot stop, per runtime owner; formwork never
  terminates the developer's JVM (§7).
- Attached evaluation is never called read-only: nothing enforces that.

Claims are marked as in [DESIGN.md](DESIGN.md): **[measured]** (research report),
**[tested]** (here: a scripted probe against real servers on 2026-12-13, Appendix A),
**[read]** (in another project's source, at the version named), **[judgment]**, **[hypothesis]**.

Guiding principle: *formwork adapts to the project's development environment without taking
ownership of it.*

Why now: a team that ran 0.2.0 on a production code base asked for evaluation in the REPL their
project already runs (DESIGN.md §7, "Open from the same report"). People who work REPL-first keep
one long-lived process with the application loaded, its data and connections open; formwork's own
REPL is a second process without any of that.

Scope: **the development flow, not the worker.** formwork serves two setups, optimized and
measured apart (DESIGN.md §7, "Two setups"). In the first, a model works alone in an environment
nobody else works in, such as the research's local Qwen in formwork's managed REPL. In the
second, a person works with one or more agents in the person's own environment. This document is
about the second. Nothing here changes the first: the managed REPL keeps its automatic reload,
whose benefit was measured there (Appendix B). Earlier revisions of this document mixed the two:
the evidence for reloading came from the worker, the reasons against it from the developer's REPL.

## Lessons from Step 0's interactive use (0.4.0 release)

From run 11 of [loop-design.md §14](loop-design.md#14-results) (Claude Code, Pi and Qwen Code in
their interactive interfaces, one project, one application, the local model) and the release
review. Each is **[judgment]** from one round of use, to be weighed when attaching is built:

1. **Restarts are ordinary.** The developer stopped and started the application mid-session;
   formwork correctly said the new process's state was not known. A grant tied to runtime
   identity (policy 5) will lapse as often as the developer restarts, so re-granting must be one
   cheap, explicit step, never an automatic follow.
2. **Several agents share one runtime.** With two or three agents open on one project, the
   pointer had to name its destination, and one agent's edit was reported to the other as "not
   by your tools". Evaluation in a shared runtime is the same problem with higher stakes: a
   grant belongs to one agent session, not to the project, and one agent's definitions are
   visible to the others (policy 10: separate namespaces are not isolation).
3. **The harness and the project already have the dialogs.** When Stop held Claude Code on a
   failed load, the agent asked the developer through its own question dialog; the choice of
   agent happened in the project's inspector. Authorization prompts should likewise use the
   harness's permission prompts and a formwork command the developer runs, not an interface of
   formwork's own.
4. **Agents reach for live evidence.** Told only "loaded", agents said "the running app has
   picked up the change", or checked the page with `curl` (run 8). Attaching would give level-3
   evidence (observed behaviour, §4 of loop-design.md); what an evaluation returns must then be
   presented as an observation of one identified runtime at one time, like a load report.
5. **Uncertain identity stays conservative.** The release added the *uncertain* runtime (a pid
   without a comparable start time, loop-design.md §3): its reports are not used as evidence.
   Policy 12 already asks again for such a process; the same check should decide which case
   applies, so that the loop and attaching agree on what "the same process" means.

## Summary

- **One more backend, no new tool.** An `nrepl` evaluation runtime behind the existing
  `clj_eval` tool and `formwork eval` command, with the same parameters.
- **Found only next to the code.** `.nrepl-port` files from the module up to the session root,
  or an explicit setting. No port or process scanning, no default ports, never a non-loopback
  host from a project file.
- **Used only when a person says so, per project and per runtime.** `formwork attach`, run by
  the user, records the grant outside the repository. Finding a REPL changes nothing, and no
  project file can grant it. The grant names the runtime it was given for; another process at
  the same port needs the person again (§4).
- **The REPL stays the developer's.** formwork opens one session per call and closes it. It
  interrupts only its own evaluations. It never starts, stops, restarts, resets or changes the
  classpath, and hooks never evaluate there. It never loads project files: that is the job of
  the project's own tools (a watcher, the editor, the developer's reset). The agent works in a
  namespace of its own session; that keeps definitions apart and isolates nothing else. A
  project setting can let it load files itself; lifecycle operations need the developer (§5).
- **The loop closes by push, and the developer points: Step 0, built without a connection.**
  The project's own loader reports what it loaded, identified by content hash; the developer's
  inspector or REPL sends an address or a value with their next message. See
  [loop-design.md](loop-design.md) (§5 here summarizes).
- **Where it leads.** [loop-vision.md](loop-vision.md) describes the loop these steps start:
  the scenarios that gain, the ideas past step 0, their order and their guardrails.
- **What survives and what doesn't.** Deadlines (by interrupt), bounded printing, an output cap,
  error reports and a report of where a call waits all survive. Stopping a busy loop does not
  (only where the developer's JVM allows nREPL's own JVMTI stop), and neither do restarts.
  **[tested]** A deadline ends formwork's wait; it does not guarantee that the evaluation or
  its effects stopped, and formwork never terminates the developer's JVM to enforce it (§7). The
  managed REPL's automatic reload does not carry over: in the developer's REPL, the project's
  tools load, and report.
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
does show that the model does not reload by itself. Whether its edit loaded has to come to the
agent, not wait to be asked for (§5).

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
  developer's JVM (the `clj-mcp.repl-tools` namespace) and then evaluates in `user`. It tells
  the agent to restart that JVM when a call does not return.
- **Loading is the agent's.** It loads nothing when files change and does not look for
  watchers. Its eval tool tells the agent: "When using `require` to reload namespaces ALWAYS use
  `:reload`".
- **Shell commands run in the developer's JVM** by default (`:bash-over-nrepl true`, in a
  session of their own).

This design differs: formwork closes its sessions, loads nothing into the developer's process,
never advises a restart, and lets the agent load project files only where the project's setting
allows it.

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
               :output-cap :client :reload :none :restart false}
 :reports     {:from "dev/dev/watcher.clj" :pid 3248094}}  ; the project's loader reports (§5)
;; :reload is the project's setting (§5): :none (the default: the agent works in its own
;; namespace and does not load project files) or :agent (it may). formwork never loads.

(evaluate! runtime {:code s :ns s :timeout-s n}) ;=> {:status :results :out :notes :header}
(report runtime)                                 ;=> lines for doctor
```

| | managed JVM (today) | managed Babashka (today) | **developer's nREPL, JVM** | **developer's nREPL, Babashka** | none |
|---|---|---|---|---|---|
| started by | formwork | formwork | the developer | the developer | — |
| live application state | no | no | **yes** | **yes** | — |
| reload before evaluating | changed namespaces and their dependents, from a clean slate | the same | **none: the project's own tools load, and may report (§5)** | the same | — |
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
  REPL without a port file (fixed-port setups). Always on the loopback interface (§6).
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

**Identity and renewal** (revised after review) **[judgment]**, the facts **[read]** where
marked. Discovery finds a candidate; it never authorizes. A port file's path and its port say
where something listens now, not what listens: the developer's REPL may have been replaced by
another of their processes, by another user's, or by nothing.

- **What formwork asks the runtime.** Only with a grant for that port file (it is an
  evaluation): one fixed expression of formwork's own, which only reads, in a throwaway session.
  It returns the process id and start time (`ProcessHandle`), `user.dir`, a digest of the
  classpath entries made absolute against `user.dir`, and the formwork-report runtime id if the
  process reports (loop-protocol.md §2).
- **What can be believed.** Everything a server says about itself can be forged by whatever
  listens. What cannot, on Linux: the owner (uid) of the socket listening on that one port, in
  `/proc/net/tcp` and `tcp6`, and whether that socket's inode is among the open files of the
  process id the server claims (`/proc/<pid>/fd`, readable for the same user only) **[read]**.
  That is a lookup of one known port and one claimed process, not a search for listeners. On
  macOS and Windows there is no equivalent without `lsof` or `netstat` process searches, which
  stay excluded.
- **The grant records the identity it was given for:** process id, start time, `user.dir`, the
  classpath digest, and whether the socket's owner was verified.
- **At every call:**
  - the same identity: used;
  - a listener of another user (Linux): refused, the grant withdrawn, and the person told;
  - a different process (the REPL restarted, or something else listens): **the grant is
    withdrawn**, and the call fails with "the REPL at … is not the process you allowed (it
    restarted, or something else listens there); run `formwork attach` to allow it". Nothing
    falls back to another runtime. The one exception is an experimental opt-in: with `formwork
    attach --follow-restarts`, on Linux, a new process is used without asking when the socket is
    verified as this user's and bound to the claimed process, and `user.dir` and the module's
    sources on the classpath are unchanged; the grant then names the new identity, keeps its
    original expiry, and the agent and `doctor` are told "the REPL restarted".
  - no identity at all (the expression fails, times out, or the server does not evaluate): not
    used, and the grant is withdrawn.
  - an identity that cannot be verified (macOS, a tunnel): used only while it is exactly the
    one granted; `--follow-restarts` has no effect, so every restart asks again.
- **Expiry.** A grant lapses seven days after it was given, whether it is used or not (a
  maximum lifetime: using it does not extend it), and at once with `formwork attach --off`.
  Discovery never renews it. A lifecycle authorization (§5) lapses with its grant.
- **Limits of following restarts** (why it stays experimental): Linux only; the check proves
  that the new listener is a process of this user bound to that socket, not that it is the
  developer's intended application (a different checkout started in the same directory passes);
  the classpath digest is compared for the module's sources only, so changed dependencies do not
  ask again; and it adds `/proc` parsing that has to follow kernel formats. Through a tunnel (§6)
  the local socket belongs to `ssh`: the owner check cannot pass, so `--follow-restarts` has no
  effect there. A process of the same user can always pretend to be the REPL; the boundary
  against that is the operating-system user (§6, rule 5).

The REPL is accepted for a module when its `user.dir` is the port file's directory (for a
granted port without a file: inside the session root) and that module's source directories are on
its classpath. A stale port file now answered by *another* of the developer's REPLs fails this
check, and the identity check above.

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
| `.formwork.edn` (the project) | name a port-file path inside the repository; set whether the agent may load project files (`:reload`, §5): `:none` as written, `:agent` only once the user trusts the file (`formwork trust`) | grant; name a host or a port; switch evaluation on |
| user configuration | set `:reload` for the user's projects | grant |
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
- loads or reloads project files. Loading is the job of the project's own tools (below).
- `require`s a namespace that is not loaded. Loading runs its top-level forms in the
  developer's process. When `ns` names an unloaded namespace, the call fails and tells the agent
  to require it itself.
- changes the classpath, sets system properties, alters global vars, installs middleware, or
  loads helper code. The one exception is the agent session's scratch namespace (below).
- evaluates from a hook (after-edit, after-command, Stop, SessionStart). Only a call of the eval
  tool or of `formwork eval` evaluates.
- retries an evaluation. Effects may not be repeatable.

**Attached evaluation is not read-only** **[judgment]**. Any form the agent sends can read and
change the application's state, call functions with side effects, write to databases and send
messages. formwork cannot make it read-only and never says it is: the tool description, the
result header and the MCP annotations (`readOnlyHint: false`, §6) say "the developer's running
process". Every refusal below is a check against *accidental interference* by an agent that
means well, not a sandbox: `(eval (read-string …))`, a function value held in a local, or the
project's own wrapper around a refused call all pass it.

**What the agent may do** **[judgment]**. With no setting, the agent evaluates in its session's
scratch namespace (below), reads the application's state, calls its functions and tries code,
as a developer would in a scratch buffer. Whether it may also load project files is the
project's choice, `:reload` under `:eval :nrepl` in `.formwork.edn` or in the developer's own
configuration:

| `:reload` | the agent |
|---|---|
| `:none` (default) | its own namespace; loading or reloading project files and definitions outside its own namespace are refused |
| `:agent` | may also load and reload project files and define in project namespaces: what clojure-mcp allows |

formwork itself loads nothing at either level.
- **Refused at `:none`**, as textual checks against accidents, not a boundary (like the seat belt
  of §6):
  - loading forms: `require` or `use` with `:reload` or `:reload-all`, `load-file`, `load`,
    `load-reader`, tools.namespace's `refresh`, clj-reload's `reload`;
  - definitions outside its own namespace: a top-level `def`-like form with `ns` naming another
    namespace, `in-ns`, `intern`, `alter-var-root`, and `defmethod` or `extend` on the project's
    multimethods and protocols.

  The answer names the setting: "Loading project files is not enabled for this REPL. Work in
  your session's namespace, or ask the user (`:reload` in .formwork.edn)." A plain `require` of a
  namespace stays allowed: for a loaded namespace it changes nothing.
- **`:agent` from `.formwork.edn` needs `formwork trust`**, like automatic verification: it lets
  code load into the developer's process without the developer asking each time. From the
  user's own configuration, an option or an environment variable it applies as set. An untrusted
  file's value counts as `:none`, and `doctor` says why.
- **Who sees it.** `formwork attach` shows the level in effect before the person confirms. The
  header and `doctor` show it too.

**Lifecycle operations need the developer** (revised after review; reverses Open decision 6).
Operations that change what the whole process is, rather than a value in it, are refused unless
the person allowed them separately: `formwork attach --allow-lifecycle`, asked for on its own
after the grant, shown in the grant and the header, withdrawn with `--allow-lifecycle off`
without withdrawing the grant, and lapsing with it:
- reloading everything: tools.namespace's `refresh` and `refresh-all`, clj-reload's `reload`;
- the system's lifecycle: Integrant REPL's `reset`, `reset-all`, `halt`, `go`, `init`;
  Component's `start`, `stop`, `start-system`, `stop-system`; mount's `start`, `stop`;
- the classpath and dependencies: `add-lib`, `add-libs`, `sync-deps`, `add-classpath`;
- the project's own lifecycle functions, which it may list in `.formwork.edn` (`:eval :nrepl
  :lifecycle [user/reset user/restart!]`). A project file can add to the list, never remove
  from it or allow.

The answer names the setting and suggests asking the user. Detection is by the operator symbol
of a top-level form, resolved in the agent's namespace: obvious calls only, as above. Ending the
process (`System/exit`, `Runtime/halt`, `shutdown-agents`) is refused always (§6, rule 8).

**Scratch namespaces, one per agent session** (revised after review) **[judgment]**:
- **Name.** `formwork.scratch.<id>`, where `<id>` is the first 8 hex digits of the SHA-256 of
  the harness's session id, so that two agents in one REPL cannot replace each other's
  `(def helper …)` or the developer's `user/system`. `formwork eval` from a shell without a
  session uses `formwork.scratch.shell`.
- **Created** at the first call of that session, with `clojure.repl` and `clojure.pprint`
  referred: the one change formwork makes to the developer's process.
- **Persistence.** In that JVM only; never written to disk. A restarted REPL has none; the header
  says so after a restart.
- **Cleanup.** Hooks never evaluate, so cleanup happens inside an attached call: at the next
  call of any session, formwork removes (`remove-ns`) the scratch namespaces of sessions that
  ended (Claude Code's `SessionEnd`, Pi's `session_shutdown`, recorded in formwork's state) or had
  no call for 24 hours. `formwork attach --off` and `formwork attach --clean` remove all of
  them; the developer may remove one at any time, and formwork creates it again on demand.
- **What it does not isolate.** Everything but the names defined in it: vars of other
  namespaces, atoms, the database, the classpath and the outside world are shared with the
  developer and every agent (the table below). A scratch namespace is a convention against
  clobbering, never a boundary; nREPL sessions are not either.

**Loading is the project's** **[judgment]**. formwork does not load files into the developer's
REPL, and it does not try to find out how the project loads them. Developers load changed files
with their own tools:
- a file watcher (beholder, hawk, dirwatch, or a thread that polls) wired to a reload or a reset;
- ring-devel's `wrap-reload`, which reloads changed namespaces on the next HTTP request;
- the editor (load file, eval on save), or the developer's own reset;
- a loader of the project's own, which loads a file differently from `require`.

`mapidentity/conj-2026`, a Clojure/conj 2026 demo (commit 78d75fc), shows why a second loader
does harm **[read]**:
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
  every 200 ms. tools.namespace works out what changed and what depends on it. Views go through
  `tr-load!`, everything else through `load-file`. The watcher starts with the application
  (`(start!)` in `user`), not with the REPL.
- **A plain `require :reload` undoes this.** From formwork or from the agent, it would redefine
  the views with Clojure's reader and without the wrappers, and the inspector loses that
  namespace. The watcher does not repair it: tools.namespace reloads a file only when the file's
  modification time is newer than its last scan (checked in tools.namespace 1.5.0) **[read]**,
  and the file has not changed.
- **Two loaders race.** Clojure does not serialize `require` between threads: only
  `requiring-resolve` takes the load lock (`clojure.lang.RT/REQUIRE_LOCK`, checked in Clojure
  1.12.8) **[read]**.

`mapidentity/parens-to-production`, a book together with the application it builds (commit
409213d), has the same kind of loader, and an agent already attached to the developer's REPL
**[read]**:
- **Its watcher** (`dev/hot_reload.clj`, a Java NIO `WatchService` on `src/` and `static/`)
  loads a changed view through the inspector's tools.reader loader and any other file with
  `load-file`. It loads that file only, not its dependents. A failed load warns the developer's
  browser (`notify-reload-error!`).
- **Its `.mcp.json` starts clojure-mcp on the developer's nREPL port** (7888). clojure-mcp
  evaluates in `user` and tells the agent to reload with `:reload` (§2). An agent that does so
  with `myapp.web.views` loads it with Clojure's reader. The project's loader falls back to that
  only when its own fails, "losing its tags + index", and logs a warning. The inspector then
  loses that namespace's element tags until the file is saved again **[judgment]**. None of the
  project's AGENTS.md files mention reloading. The inspector depends on the agent not following
  its tool's advice.

Finding out from outside how a project loads is brittle. conj-2026 uses none of the watcher
libraries, and its loader is ordinary code. splint depends on beholder and clj-reload, but starts
its watcher from a `(comment …)` block, and that watcher rebuilds a configuration, not code
**[read]**. Whether a watcher runs depends on what the developer did in the REPL that day.

Earlier revisions of this document had formwork reload what the agent changed, with gates for
records, protocols and state, an analysis of dependents that captured old code, and detection of
watchers. They are dropped (the history is in git).

In every case formwork's own repairs and formatting write files. In a project whose watcher
runs, a broken edit can therefore be loaded (and fail in the developer's log) before the repair
that follows it. That is the project's watcher at work, and the report below makes it visible.

**Closing the loop, and the developer pointing: Step 0** (replaced after review). What stood
here, a report file per project matched by modification time, is redesigned and built without
any connection in [loop-design.md](loop-design.md): the agent's edits are matched to the
project's own load reports by the content hash of the text the loader read; one append-only file
per reporting process, in one directory per user; pointers and shared values delivered with the
developer's next message, once, to one session. It needs no grant and runs no code in the
developer's process, so it is independent of everything in this document. Attaching would add
one thing to it: `clj_eval` results carry the same unseen load reports.

Two points from the earlier text concern attached evaluation and stay:
- **Nothing is pushed into the developer's tools.** The agent's values wait in its scratch
  namespace for the developer to look at. It does not `tap>` them: that would also run the tap
  functions the project installed (Portal and the like).
- **ClojureStorm and the agent**, in parens-to-production **[read, at 409213d]**:
  - **Recording is on only while a page renders.** `trace/setup!` starts with it off, so that
    "REPL evals, and idle time accrete nothing". The agent's evaluations are not recorded, except
    perhaps one that runs `myapp.*` code while a page renders (not checked in FlowStorm)
    **[hypothesis]**.
  - **The agent's page requests are recorded, and they evict.** The tracer keeps one page visit
    and clears it on a full navigation; a client without `Sec-Fetch-Mode`, such as curl, counts
    as one. An agent that checks its change by fetching a page from the developer's server
    replaces what the developer's overlay shows. formwork does not see those requests. The
    project can route or mark them; its end-to-end server (port 9876) is a separate process.
  - **The heap is capped.** The `:storm` alias sets 2 GB on purpose, so that a leak fails fast.
    The agent's evaluations share that heap, and bounded printing does not bound memory (§7).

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
   made by a person with `formwork attach`, for the runtime identity it shows (§4), for seven
   days at most, revocable at any time. Another process at the same port withdraws the grant
   and needs the person again.
   - The command shows what it found: port file, versions, `user.dir`, modules served,
     safeguards (whether busy loops can be stopped).
   - It asks for confirmation in a terminal. It also shows the project's `:reload` level and
     what it lets happen (§5); by default: "the agent works in its own namespace; nothing loads
     project files". It records the grant in
     `$XDG_CONFIG_HOME/formwork/attach.edn`, outside every repository.
   - `formwork attach --off` withdraws it; `--status` shows it.
   - In harnesses: `/formwork:attach` in Claude Code (`disable-model-invocation: true`, as
     `/formwork:trust`), `/formwork attach` in Pi. Both are commands only the user can start.
2. **Projects cannot grant.**
   - `.formwork.edn` may name a port-file path in the repository and set the `:reload` level
     (§4, §5), nothing else.
   - Trusting `.formwork.edn` (`formwork trust`) is not consent to attach. Trust is about running
     the project's own code without asking: its commands, and at the `:agent` level, the agent
     loading its files into an attached REPL. Attaching is about the developer's process
     and its data.
3. **Misleading discovery files are refused or caught.**
   - A port file under version control is refused.
   - A port file that is a link out of the repository is refused.
   - A stale file pointing at another of the developer's REPLs fails the identity check (§4).
   - `kill -9` leaves the port file behind. **[tested]**
4. **Loopback only.**
   - nREPL has no authentication **[read]**, and its connection is plain text.
   - formwork connects to `127.0.0.1` and `::1` only. There is no `--host`, and no project or
     discovered file can name a host. A remote REPL is reached through a tunnel the developer
     sets up (`ssh -L 7888:localhost:7888 host`), which makes it loopback here; the identity
     check then cannot verify the socket's owner (§4).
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
   - Calls to reset, refresh, start, stop or `add-lib` functions: refused unless the grant allows
     lifecycle operations (§5).
   - Below the `:agent` level, the agent's loading forms and definitions outside its own
     namespace are refused the same way (§5).
9. **A record.**
   - Every attached evaluation goes to a log in the state directory (0600, rotated at 1 MB):
     time, session, the code's first 500 characters, outcome, and whether it was stopped.
   - `formwork attach --log` shows it. The developer can see what an agent ran in their process.

`SECURITY.md` would gain a row: *evaluation in the developer's REPL — off — yes: any code, in the
developer's running process, with its data and connections — the user, per project
(`formwork attach`), then the agent through the tool the harness lets it use.*

## 7. Execution guarantees and limitations

**Who owns the process decides what a safeguard can do** **[judgment]**. formwork owns its
managed REPL: a deadline there ends in a kill, nothing outlives the call, and the agent is told
its state is gone. In the developer's process formwork owns nothing but its connection and its
sessions. There a deadline ends formwork's *wait* and sends nREPL's `interrupt` for formwork's
own evaluation. Neither guarantees that the evaluation stopped, nor that threads or futures it
started stopped, nor that effects it caused were undone or did not happen later (a database
write in flight, a message queued). formwork never terminates, restarts or signals a
developer-owned JVM to enforce a timeout or a limit, and never tells the agent to.

| safeguard | managed JVM (today) | developer's nREPL, JVM 25 | developer's nREPL, Babashka 1.13 |
|---|---|---|---|
| deadline | watcher; kill | client-side wall clock; at expiry `interrupt` (session + id) on the same connection, then up to 6 s for the answer | same |
| …a call that waits (sleep, promise, lock) | stopped | stopped (`InterruptedException`) **[tested]** | stopped (sleep) **[tested]** |
| …a busy loop or a loop that prints | stopped (kill) | **keeps running on one core**: after the interrupt the session answers again on a new thread, the old one spins on **[tested]**. Stopped after 5 s only if the JVM was started with `-Djdk.attach.allowAttachSelf`: nREPL then loads its own JVMTI agent (the JVM prints a warning) and stops the thread, which "risks state corruption" **[tested]**, **[read]** | **keeps running on one core**, no way to stop it **[tested]** |
| bounded printing of values | echo with print length 100, level 10; clip 3,000 | `nrepl.middleware.print/print` `nrepl.util.print/pr` with `print-length` 100, `print-level` 10, and `quota` 3,000: `(range)` came back as `(0 1 2 3 4 ...)` with length 5, or truncated at the quota with status `truncated` **[tested]** | same **[tested]** |
| output cap | 12,000 chars, then the evaluation is aborted | client-side: formwork stops collecting at 12,000 characters and interrupts; the *flood* to formwork stops, the loop itself as in the row above; nREPL's `out-quota` used where the server has it (master) | same |
| errors | short message, ex-data, project frames | nREPL's message (`Execution error (ArithmeticException) at …`) **[tested]**; project frames from one fixed expression of formwork's, which only reads `*e`, in the same session before closing | message and location |
| first error stops the rest | yes | **no** in 1.8.0: later forms still ran **[tested]**; formwork sends the top-level forms one at a time (its reader already splits them) | same |
| stall diagnostics | early stop when the whole JVM idles 15 s | no early stop: in a running application other threads use the CPU and may still deliver what the call waits for. At the deadline, a fixed expression of formwork's, which only reads, in a second, throwaway session reads the call's thread (named after its session) and formwork classifies the frames with `hang.clj`'s patterns, outside the REPL **[tested]** for reading the stack | none (no thread CPU times; interpreter frames) |
| what was left running | nothing (killed) | at the next call, a fixed probe of formwork's, which only reads, looks for threads named after formwork's earlier sessions that still run; result header and `doctor` say "1 evaluation formwork started is still running in your REPL; formwork cannot stop it" | not detectable |
| connection loss | daemon restarted, "definitions are lost" | refused: "REPL not running"; reset during a call: "the evaluation may still be running in the developer's REPL"; `unknown-session`: "the REPL restarted"; never retried | same |
| cost of a call | one local round trip plus the reload scan (not measured here) | 145–181 ms for connect, clone, evaluate, close; ~200 ms with Babashka's start **[tested]**. Much of it is the 40 ms delay per reply that nREPL master removes (#507) | not measured |

**Promised** **[judgment]**:
- formwork stops *waiting* at the deadline;
- it asks nREPL to stop the evaluation, its own evaluations only;
- it keeps what reaches the agent bounded;
- it says plainly what it could not stop.

**Not promised:**
- that an evaluation ends;
- that the application's state is as before;
- that memory stays bounded. Printing is bounded, not what an evaluation allocates. An
  `OutOfMemoryError` is thrown in whichever thread allocates next, the developer's server
  included. parens-to-production caps the heap of its ClojureStorm setup at 2 GB **[read]**.

The timeout text never tells the agent to restart anything. It says: "The evaluation did not stop
when interrupted and is still running in the developer's REPL (one CPU core). formwork does not
restart it. Tell the user; do not retry." For contrast: 7 of 182 research evaluations reached
their deadline **[measured]**; each ended with formwork restarting its own REPL and telling the
agent that its state was lost.

## 8. What the agent sees

**The same tool.** `clj_eval` keeps its parameters (`code`, `ns`, `timeout`); no new tool. The
description changes with the runtime. The MCP server reads it at start, and Pi at every prompt.
When attached, at the default level, the description reads:

> Evaluate Clojure code in the developer's running REPL (nREPL, services/api). It holds the live
> application: its state, data and connections are real, and what you evaluate can change them.
> Work in your session's own namespace, `formwork.scratch.3fa1c2d9` (the default without `ns`):
> read state, call functions, try code; it keeps your definitions apart, nothing else. Changed
> files are not loaded into this REPL. Loading or reloading project files, defining in the
> project's namespaces, and refresh, reset or other lifecycle operations are refused here unless
> the user enables them. A loop that does not stop cannot be ended by formwork.

The sentence about changed files says instead:
- at `:agent`: "Changed files are not loaded for you. You may load them
  (`(require 'x :reload)`) and define in project namespaces; both change the developer's running
  application."
- where the project's loader reports (§5): "This project loads changed files itself; after each
  edit you are told whether it loaded them. Do not load files yourself."

**A header**, on the first result of a session and whenever any of it changes:
- the runtime changes;
- the REPL restarts;
- a safeguard is lost.

It does not repeat on every call: repeated notes were a defect in the research's early runs. For
example:

```
;; developer's REPL: nREPL 1.8.0, JVM 25, services/api/.nrepl-port — live application state;
;; your own namespace; changed files are not loaded; a runaway loop cannot be stopped here
```

Otherwise the middle of the second line reads "you may load changed files" (at `:agent`) or "the
project loads changed files and reports" (where its loader reports).

This answers, in one place:
- which runtime;
- whether it holds live state;
- which module it serves;
- which safeguards are missing;
- who owns it;
- who loads changed files.

The managed runtime gets a matching first-call header: "formwork's own REPL: fresh process,
changed files reloaded before each call".

**Changed-files note** **[judgment]**. One line before the result when files changed since the
agent's last evaluation: ";; changed since your last evaluation, not loaded by formwork:
src/shop/cart.clj (shop.cart)". Where the project's loader reports, there is no such note: its
reports say what loaded.
formwork knows what changed from its own file index, with no evaluation.

**doctor**, a new block:

```
Evaluation (clj_eval, formwork eval)
  Tool: on (:tools in .formwork.edn)
  Runtime: the developer's REPL — nREPL 1.8.0, Clojure 1.12.8, JVM 25
  Found: services/api/.nrepl-port (answering; user.dir and classpath match)
  Grant: for this process (pid 3248094, started 09:10; socket owner verified); a restart asks
    again; lifecycle operations not allowed
  Owner: the developer; formwork never starts, stops or restarts it
  Agent loading: none (the default; :reload in .formwork.edn): each agent session works in
    its own formwork.scratch.<id>; its loading forms and definitions elsewhere are refused
    (the other level, agent, needs `formwork trust` when set in .formwork.edn)
  Load reports: from the project's loader (pid 3248094, watching since 09:12); last:
    src/demo/views.clj loaded at 09:31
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
| runtime identity and renewal | grant, then restart the REPL on the same port file: the call fails, the grant is withdrawn, nothing else is used, until `formwork attach` again; with `--follow-restarts` on Linux: used, "the REPL restarted" said once, the original expiry kept; a grant 7 days old: lapsed although used daily; `--off`: the next call has no grant; a listener of another user (a second test user) on the granted port: refused and the grant withdrawn; a server that cannot answer the identity expression: never used | bb, JVM, two users |
| loopback only | a port file in a project and `.formwork.edn` naming a host: never connected anywhere but 127.0.0.1/::1 (the recording fake listens on another interface and receives nothing) | fake |
| lifecycle operations | `refresh`, Integrant `reset`, `add-lib` and a function listed under `:lifecycle`: refused with the setting named; allowed after `formwork attach --allow-lifecycle`; a `.formwork.edn` cannot allow them | fake, JVM |
| scratch namespaces | two sessions define `helper`: two namespaces, neither value replaced; a session that ended and one idle for 24 h (clock injected): removed at the next call of another session, never from a hook; `--clean` removes all | JVM |
| never ending the developer's process | a deadline on a busy loop: the server's pid and start time unchanged afterwards; no signal sent (the test runs the server under a wrapper that logs signals) | JVM |
| unbalanced code, ending forms | not evaluated, repair offered; `(System/exit 0)` refused | fake |
| loading levels | default: no load is sent; `(require 'x :reload)`, `load-file`, a `defn` with `ns` naming a project namespace, `in-ns` and `alter-var-root` are refused, naming the setting; a plain `require` of a loaded namespace runs; the note lists changed files. `:agent`: loading forms and definitions run. `:agent` from an untrusted `.formwork.edn` counts as `:none` and `doctor` says why; trusted, it applies; the file changed, it needs trust again; from the user configuration it applies | fake, JVM |
| conj-2026, as an acceptance check | at commit 78d75fc plus the local patch of `examples/loop` (Step 0 already reports), run as an unprivileged user: the agent's `(require 'demo.views :reload)` is refused at the default level; an evaluation in its scratch namespace reads the running application's state; the views keep their `data-src` attributes; formwork sent no load | JVM |
| parens-to-production, a second acceptance check | at commit 409213d with the report calls in `dev/hot_reload.clj`, under `:dev:storm`, run as an unprivileged user (Datomic in memory): elements keep `data-myapp-src`; the agent's `(require 'myapp.web.views :reload)` is refused; an agent evaluation leaves the recorded visit as it was | JVM |

**Experiments.** The real-model experiments, attached evaluation (arms C and D) against and with
the Step 0 load reports, and pointing, are planned in
[loop-research-plan.md](loop-research-plan.md), with hypotheses and stopping rules fixed in
advance. They replace the experiment proposed here before the review.

## 10. Implementation plan

Each step lands with its tests and documentation. Sizes are estimates.

0. **Load reports and pointing (Step 0): done**, released in 0.4.0, redesigned
   (loop-design.md). It needs nothing below, and nothing below needs it.
1. **Client** (`formwork.nrepl`, ~300 lines): connect, `describe`, `clone`, `eval` (form by
   form, print options and quota), `interrupt` on the same connection, `close`, `ls-sessions`,
   wall-clock deadline, output cap, routing replies by id. Unit tests against the fake server.
2. **Discovery** (~120 lines in `formwork.discovery`): candidates, file checks, git-tracked
   check, liveness with `describe`, module mapping.
3. **Grant and identity** (~250 lines): `formwork attach` (`--off`, `--status`, `--log`,
   `--port`, `--port-file`, `--follow-restarts`, `--allow-lifecycle`, `--clean`), terminal
   confirmation, store in `attach.edn`; the identity expression, the Linux socket-owner check,
   renewal and expiry (§4); the Claude Code command and the Pi `/formwork attach`.
4. **Selection and routing** (`formwork.eval`, ~150 lines): one path for `formwork eval`, MCP
   `clj_eval` and Pi. Descriptions, header, MCP annotations, the lock, the session list for cleanup.
5. **Safeguards** (~270 lines):
   - where-it-waits report (`hang.clj`'s patterns moved to a namespace both sides use);
   - project frames;
   - detection of evaluations left running;
   - the loading levels: the setting and its trust, refusal of loading forms and of definitions
     outside the agent's namespace (~70 lines);
   - refusal of lifecycle operations unless allowed (~40 lines);
   - scratch namespaces per session, their cleanup (~60 lines);
   - refusal of unbalanced code and of ending forms;
   - evaluation log.
6. **doctor** (~60 lines).
7. **Documentation:** `configuration.md`, `SECURITY.md`, README, the adapters' READMEs, CHANGELOG.
8. **CI:** Babashka-server tests on Linux and macOS; JVM nREPL tests on Linux.
9. **Release:** no version is committed. Not before 0.3.0 (the field-report work already on
   main) and Step 0's review; marked experimental until the experiments of
   loop-research-plan.md or real use say more.

## 11. Open decisions

Each with a recommendation.

1. **Session lifetime.** Per call (recommended: today's semantics, robust to nREPL #512). Or per
   agent session, which keeps `*ns*` and `*1` but needs a long-lived connection: the MCP server
   has one, the Pi tool calls the command line each time.
2. **Default namespace.** Revised after review: one scratch namespace per agent session, with
   the lifecycle of §5 (recommended: neither the developer's helpers nor another agent's are
   replaced by accident). Or one shared `formwork.scratch`, or `user`, where clojure-mcp
   evaluates. None of them isolates application state.
3. **Falling back to the managed REPL** when the granted REPL is down. **Decided: no** (policy
   7 above). Was: no (recommended: live
   state and reloading differ, and the agent should not have to notice a switch). Or yes,
   announced in the header.
4. **Grant scope.** **Decided** (policies 2–6, 12): per session root, port file *and runtime
   identity*; a changed identity withdraws the grant; `--follow-restarts` is an experimental
   Linux opt-in; seven days at most from the grant, revocable. Before: lapsed after 7 days
   unused. The earlier recommendation,
   per port file until withdrawn, trusted whatever listens there next. A user-wide "any of my
   projects" stays rejected: it comes close to switching on because something was discovered.
5. **Concurrency.** One formwork evaluation at a time per REPL (recommended), or calls in
   parallel.
6. **Reset, refresh and `add-lib` calls.** **Decided** (policy 8): refused unless the person
   gives the separate lifecycle authorization (§5). The earlier recommendation,
   allowed as the agent's choice with the log as the record, let an agent restart the
   developer's system without the developer.
7. **Loading changed files** (§5). formwork never loads; the project's tools do. The agent's
   setting `:reload` is `:none` by default, or `:agent`. Sub-questions:
   - whether `:none` *refuses* the agent's loading forms and definitions outside its own
     namespace (recommended: a project like conj-2026 is then safe with no setting, and
     parens-to-production's inspector no longer depends on the agent ignoring clojure-mcp's
     advice) or only notes them;
   - whether `:agent` is needed at all, once load reports exist.
8. **ClojureScript REPLs** (shadow-cljs: `.shadow-cljs/nrepl.port`, then switching to a build's
   runtime). Out of v1; reported by `doctor`.
9. **Remote hosts, TLS, Unix domain sockets.** Loopback TCP only; remote through the
   developer's own tunnel (§6). Unix sockets (nREPL `--socket`) are the better local transport:
   file permissions instead of an open port, and the owner is the file's. Support them next, if
   Babashka can open them (not checked).
10. **Checking who listens on a port.** Revised after review: on Linux, look up the one granted
    port's socket owner in `/proc/net/tcp` and `tcp6`, and its inode among the claimed process's
    open files (recommended, §4): the identity expression's answers can be forged by whatever
    listens. `lsof` and process searches stay excluded; elsewhere the conservative grant applies.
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
16. **Load reports and pointing.** Decided and built in Step 0 (loop-design.md §16 lists what is
    still open there: targeting a session from the project's side, the prompt hook's cost,
    releasing the library).
17. **Workers inside the flow.** An agent the developer works with may hand a task to a worker,
    such as a local model. The worker works in its own environment (a worktree, its own managed
    REPL) and returns a change (recommended: it is then optimized as a worker, and the developer's
    REPL sees only the agents the developer works with). Or it shares the developer's REPL at the
    `:none` level.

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
every configuration with `clj_eval`). They use no model calls and no evaluation. The runs are the
worker setup of the scope note at the top: the research's local Qwen model, working alone in
formwork's managed REPL.

- **Automatic reloads.** An evaluation counts as following an automatic reload when its result
  carries the managed REPL's `;; reloaded …` or `;; RELOAD FAILED for …` line.
- **Explicit reloads.** The agent's own reloads were found with the textual rule of the
  research's `bench/scripts/eval_usage.py` (`:reload`, `load-file`, `load`, tools.namespace,
  `refresh`).
- **Use of a reloaded namespace.** "Used" means the code names a reloaded namespace, requires it
  with an alias and calls through that alias, or evaluates with it as `ns`.
