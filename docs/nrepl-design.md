# formwork and the project's own nREPL: design

Status: **released in 0.5.0, experimental, optional and off by default.** Decisions reviewed on
2026-12-14 (R0), implemented (R0a: as built), reviewed twice for security, and settled for the
release (R0c: the five remaining decisions). User documentation: [attach.md](attach.md). First
written 2026-12-13,
revised after two reviews that day, reassessed against the released 0.4.0 on 2026-12-14. Every
default stays as it is: the `clj_eval` tool is off, and when it is switched on it evaluates in a
process formwork starts.

**Reading order.**
- **R0** is the decision record of the review: what was approved, changed or deferred. **R0a**
  records how the implementation settled what R0 left open. **R0b** was the readiness
  assessment, and **R0c** records the owner's final decisions for the release; where they
  differ, R0c holds.
- **Part I (R1–R14)** is the reassessment against 0.4.0 as it was reviewed: what changed, the
  decisions, the minimal first version, its tests and its plan. Where it differs from R0, R0
  holds.
- **Part II** (from "Lessons" on) is the revision of 2026-12-13, kept as the detailed reference.
  Where Part I changes it, Part II says so in place.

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
13. **Security guarantees and safeguards are named apart.** What formwork enforces on its own
    code paths is kept separate from its checks against accidental interference (R9).
14. **The research-backed defaults stay as they are.** `clj_eval` is off by default, and formwork's
    own REPL keeps its automatic reload.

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

## R0. Decision record (review of 2026-12-14)

The review accepted the reassessment with the changes below. Where R0 and R2–R14 differ, R0
holds. The target is formwork 0.5.0: experimental, optional, off by default, and not published
before the implementation and its validation have been reviewed.

| # | decision | as adopted |
|---|---|---|
| D1 | a separate tool | **Approved.** `clj_attached_eval` is a separate, optional tool. `clj_eval` keeps meaning formwork's own REPL. The two share parsing, result formatting and the limits, but not the ownership or stopping of the process. A per-tool permission given for `clj_eval` does not cover `clj_attached_eval`; a server-wide rule (`mcp__formwork__*`) covers both. formwork's own grant is required whatever the harness allows. No further tools without a concrete need |
| D2 | terminal authorization | **Approved.** `formwork attach`, in a terminal, shows the project, runtime, endpoint, process identity and scope, then asks. It refuses without a terminal and has no flag that confirms for it. Repository configuration, `formwork trust`, port files, runtime reports and agent tool calls never authorize. The terminal check is a safeguard against accidents, not proof that a person typed: a process with the user's privileges can get around it. Harness commands are deferred |
| D3 | identity | **Approved, operating system first, with a macOS condition.** Linux: the exact listening endpoint, the socket's owner, the process and its start time, the accepted connection, the working directory, and the link to the reporting runtime, checked before code is sent and again between discovery, grant, connection and evaluation. A verified listener does not vouch for later connections: each connection is checked. Headers and server answers are claims; an identity expression is never a substitute for the grant or for endpoint verification. macOS: the targeted `lsof` check is investigated first; if it cannot give the same guarantees, attached evaluation is Linux-only, and says so. The rest of formwork works on macOS as before |
| D4 | selection | **Approved.** Step 0's root rule; one eligible, granted runtime is used; several need an explicit runtime id; never a silent choice, never a fallback to formwork's own REPL, never an unrelated runtime |
| D5 | scope | **Changed.** Two things are kept apart: the *grant* to use one runtime of the project, and the *admission* of agent sessions to use that grant. By default no future session is admitted: the developer admits a session, or an explicit set, from the session registry. Admitting every session of the project, later ones included, is a deliberate opt-in, offered only if it stays simple and clearly worded (*R0c: not built, and off the roadmap*). A grant records the project, the runtime identity, the endpoint, the admitted sessions, when, until when (seven days at most) and how. Admission never extends the grant; a session's admission ends with the session; an identity change ends the grant; revocation is explicit; nothing renews by itself |
| D6 | the calling session | **Conditional.** The session must be identifiable whenever admission depends on it. `CLAUDE_CODE_SESSION_ID`, Pi's session id and any Qwen Code mechanism are tested against the registry, after a resume, `/clear`, a session switch, an extension reload, an MCP server restart, and with several agents at once. A session that cannot be identified reliably is refused, never treated as admitted. Session ids are not secrets or credentials |
| D7 | nREPL sessions | **Approved.** One cloned session per evaluation, closed afterwards where possible; never another client's session closed or interrupted. formwork records the sessions it created so that it can clean up after a client failure, only in the same verified runtime and only those sessions; never sessions found through `ls-sessions`. What closing does not stop is documented |
| D8 | scratch namespaces | **Approved.** One per agent session, distinct across agents and invocations. Definitions persist between evaluations. No unrelated namespace or var is ever removed. A naming convenience, never isolation |
| D9 | agent loading | **Deferred.** Only the no-loading policy. Obvious direct loading forms are refused, as a safeguard, not as enforcement. The project owns loading, reload order, lifecycle, state and dependencies |
| D10 | lifecycle authorization | **Deferred.** No separate authorization in 0.5.0. Obvious direct calls that reset components, refresh or reload namespaces, change dependencies or the classpath, stop or restart the application, or end the JVM are refused, best effort |
| D11 | restart following | **Deferred.** A restart needs a new grant; nothing moves to a new process |
| D12 | concurrency | **Approved, with a rule for uncertain outcomes.** formwork's evaluations against one runtime are serialized, with a bounded wait; others' are not managed. After an evaluation whose end is not known (*unconfirmed*, *connection lost*), formwork refuses further evaluations in that runtime until the developer acknowledges it, or until formwork can establish that its own evaluation has ended. Releasing the lock does not mean the runtime is idle. Nothing is retried |
| D13 | visibility | **Approved.** Off by default; enabling the tool authorizes no endpoint. Without a usable grant: a short "no runtime is attached", which does not invite a search |
| D14 | logging | **Changed.** No code and no values by default. The log keeps the runtime identity, the agent session, an evaluation id, the time, duration, outcome, interrupt or timeout, and the grant it used; no credentials, data, exception payloads or output. Bounded retention, mode 0600. More for research only as an explicit, documented opt-in. No evidence store |
| D15 | Babashka REPLs | **Approved, subject to testing.** Supported operations and limits stated per implementation; where an interrupt cannot stop a computation, the result says so |
| D16 | doctor | **Approved.** Before a grant: discovery files and operating-system facts only, no connection, no evaluation. `formwork attach` may negotiate the protocol after the endpoint checks. After a grant: runtimes, endpoint, scope, expiry, admitted sessions, availability, limits; no application data |
| D17 | Pi | **Approved.** Pi's confirmation before the first attached evaluation of each interactive Pi session, unless the developer admitted that exact session in the terminal. It names the runtime: not a generic yes. Without an interactive interface, the evaluation is refused with the reason. Other harnesses: investigated, not required (*R0c: the dialog admits a session to an existing grant only; Claude Code and Pi are the supported harnesses*) |
| D18 | release | **Approved.** 0.5.0, experimental, optional, off by default; not published before review. *Reviewed, decided (R0c) and published as 0.5.0.* |

**Order of work** (from the review): 0.4.1; this record; operating-system identity; harness
session identity; the client; grants and admission; the tool; the loop's context; tests; real
servers; the slice; an independent security review; fixes; measurements; documentation; a
readiness assessment. If endpoint identity, session identity or authorization cannot be
established as required, the affected capability is not built: the policy is not weakened.

## R0a. As built (branch `nrepl-attach`, 2026-12-14)

How the implementation settled what R0 left open, and where it is stricter. Nothing in R0 was
weakened.

- **D3, macOS.** `lsof` is asked about the known pid and port only: the LISTEN row, and after
  connecting the ESTABLISHED row whose ends are formwork's own. That gives the same answer as
  Linux for "this process holds it". It cannot tell "nothing listens" from "another process
  listens", and formwork does not search further, so both refuse. **Tested in CI** (GitHub's
  macOS runners, nREPL 1.5.1 with cider-nrepl, 1.8.0, Babashka's server), not by hand. So
  macOS is supported at the "tested in CI" level.
- **D5.** The opt-in admitting a project's future sessions is **not built** (deferred): every
  admission names a session. Admission through Pi's dialog is recorded as `:via :pi-confirm`.
- **D6.**
  - Claude Code and Qwen Code pass the session to the MCP server in the environment
    (`CLAUDE_CODE_SESSION_ID`, `QWEN_CODE_SESSION_ID`) and keep it after `/clear` **[tested]**.
  - formwork's hooks therefore record the harness process that runs each session (up to three
    ancestors, pid and start time). The server accepts its session only when its parent is that
    process and the session is that process's latest; otherwise it refuses and asks for a
    reconnect.
  - Pi passes its session id with every call.
  - Session ids are no secret. So `formwork attached-eval`, the command Pi's extension calls,
    also needs a secret of the Pi process. Its hash is registered at the session's start, and
    it is not replaceable while that process runs. This was added after an agent's shell was
    found able to pose as an admitted session through that command.
  - Qwen Code's mechanism was tested for identification only; formwork has no Qwen Code adapter
    in this branch.
- **D7.** formwork lists the sessions it opened per runtime in a file. At the next call it closes
  only those that the same, verified process still lists.
- **D8.** The scratch namespace is `formwork.scratch.s` plus 8 hex digits of the session id's
  SHA-1. It refers `clojure.repl` and `pprint`. A named `ns` must be loaded; definitions are
  refused there.
- **D12.** The marker that stops further evaluations also covers **interrupted** evaluations.
  nREPL 1.5.1, 1.8.0 and Babashka's server answer "interrupted" to a busy loop that then keeps
  running on Java 25 **[tested]**. It also covers an evaluation during which formwork itself was
  stopped.
- **D17.** Pi's dialog is a choice with "No" first, so that Enter does not admit. A "No" holds for
  the session (not asked again; the agent is told not to retry). With a real model, the first
  wording led to an immediate retry **[tested]**.
- **The label** leaves the loader's reports out when the live loop is off, so research arm C
  (live evaluation without loader reports) is possible.
- **Latency.** The client sets TCP_QUICKACK on Linux: without it, every evaluated form waited
  about 40 ms for a delayed acknowledgement **[measured]**.
- **Policy 6 of the second review** (following restarts) is not built: D11 deferred it.

**After the independent review of 2026-12-14** ([loop-security-review.md](loop-security-review.md),
"Attached evaluation"):
- **Bounds.** Every limit is now per message and per request, not only per value:
  - 1 MiB kept per message;
  - 1,000 replies per request;
  - 100 values per form;
  - 64 statuses;
  - exception texts cut like values.
- **formwork's own commands.**
  - A key is set only on a new session, or in place of one whose process has gone, and a
    process has one key.
  - `formwork attached-eval` must be called by the process that registered the key.
  - A session's harness is the one it was first registered with.
  - The command refuses unless the user switched the tool on.
  - Pi's "yes" names the grant the dialog showed.
- **Store and lock.**
  - The lock file is created in place, never renamed over.
  - The grant store changes under a lock, and revocation removes grants by id.
  - The grant and the admission are read again inside the lock and before each form, so a
    revocation stops the next form.
- **Admission** ends with the session's end, also when the same session id comes back
  (`:last-ended-at` in the registry).
- **Fail closed.** Without a private state directory, nothing is sent: no lock, no marker.
- **Text.** Text from the application, the server or a report is shown without control
  characters. The application's output is indented, so that no line of it reads like
  formwork's.
- **After a second review of the fixes:**
  - every decoded value counts toward the message budget;
  - `formwork attached-eval` serves a Pi process only when Pi's input is a terminal (the D2 bar);
  - a key replaced after its process has gone ends the admission;
  - an admission older than the session's registry entry does not count;
  - the grant store counts only in a private directory;
  - the registry changes under a lock;
  - sessions are registered for attached evaluation also with the live loop off.
- **Remaining, by design:** a process of the same user can still get around formwork:
  - by editing its files;
  - by driving a terminal of its own and registering a session of its own;
  - or, for an admitted Claude Code session, by starting formwork's MCP server itself to skip
    Claude Code's per-tool prompt.

  Unbalanced delimiters were repaired before evaluation, as in `clj_eval`, and the label said
  so. *R0c replaced this: malformed code is refused.*

## R0c. Final decisions for the 0.5.0 release (2026-12-14)

The owner reviewed the implementation, its validation and the two security reviews, and approved
it. The five decisions R0b left open were settled as follows. Each one is implemented and
tested.

1. **Pi's dialog stays (D17).**
   - It admits one Pi session to a grant the developer already gave in a terminal. It never
     authorizes a runtime, and terminal authorization of the runtime is unchanged.
   - It names:
     - the project;
     - the runtime (id, pid, start time);
     - the endpoint and how its identity is checked;
     - the session;
     - the scope: this session only, any code it sends, until the grant ends or is revoked;
     - the expiry;
     - that the code shares and can change the application's live state;
     - that it can have side effects that revocation does not undo.

     Test: `pis-dialog-says-what-it-admits`.
   - Without an interactive Pi in a terminal, attached evaluation is refused; nothing skips
     the dialog.
   - Neither the terminal nor the dialog is proof that a person answered. Processes of the same
     user can get around both (R9; attach.md, "Security limits").
2. **Malformed code is refused, not repaired** (replaces R0a's repair before attached
   evaluation).
   - The whole submitted code is read first with formwork's reader check (Babashka's reader,
     edamame: no read-time evaluation, tagged literals not evaluated).
   - Code that does not read is refused with the reader's diagnostic, and none of it is sent:
     nothing is inserted, removed, rewritten, retried or evaluated in a repaired form. A
     malformed later form therefore runs no earlier one.
   - The check also refuses what Clojure's reader always rejects and edamame accepts: `#?@` at
     the top level, and an `#inst` or `#uuid` its reader would not accept (the final review's
     D1).
   - What is sent is each top-level form as the agent wrote it, cut out of the code by
     position (D2: rewrite-clj's own text of a node turns `\r` into `\n`). nREPL's reader
     still turns a carriage return in the code into a newline, for any client.
   - Code nested so deeply that a reader exhausts its stack is refused, and no tool's input
     ends the MCP server that way (D3).
   - Source-file repair and the managed `clj_eval` keep their repair.
   - Tests: `malformed-code-is-refused-before-anything-is-sent`,
     `reading-the-code-evaluates-none-of-it`, `deep-nesting-does-not-end-the-mcp-server`.
   - **Residual:** what depends on the process is decided there, form by form: an alias
     (`::alias/kw`), a tagged literal the process has its own reader for (or none), and
     compiling. Such a later form fails in the runtime after the forms before it ran
     [tested against nREPL 1.5.1].
3. **No opt-in for future sessions (D5).**
   - Each agent session is admitted explicitly. New, resumed and replacement sessions are never
     admitted because another session of the project was. A resumed Pi session in a new process
     is admitted anew (R0a).
   - Grants last at most seven days.
   - The opt-in is removed from the roadmap. It may be reconsidered if development experience
     shows a need.
4. **A project's `.mcp.json` may register the tool.** Four things are kept apart:

   | | what | who can establish it |
   |---|---|---|
   | 1 | the tool's registration and visibility | the user's configuration, `FORMWORK_TOOLS`, or the MCP server's arguments: a project's `.mcp.json` too (`formwork mcp --tools attached-eval`), never `.formwork.edn`, trusted or not |
   | 2 | the harness's permission to call it | the harness (Claude Code's permission prompt or rules) |
   | 3 | runtime authorization (the grant) | the developer, in a terminal, only |
   | 4 | session admission | the developer, in a terminal, or in Pi's dialog for a Pi session |

   Nothing a repository holds can establish 3 or 4:
   - create a grant;
   - admit a session;
   - extend an expiry;
   - skip an identity check or a confirmation;
   - switch on restart following or lifecycle operations;
   - loosen a refusal or a bound.

   Project trust (`formwork trust`) does not change this. Tests: `a-repository-grants-nothing`,
   `the-tool-is-off-by-default`. A server-wide permission in Claude Code (allowing every tool of
   formwork's server) skips its per-tool prompt. It does not replace the grant or the admission.
5. **Harnesses and platforms.**
   - Attached evaluation is supported in Claude Code (formwork's MCP server) and Pi (formwork's
     extension), both validated with a real model.
   - Qwen Code passes its session id as Claude Code does, but that alone does not establish
     that authorization behaves correctly, and it was not validated. Its sessions are refused,
     and the MCP server offers the tool only under Claude Code (`CLAUDE_CODE_SESSION_ID`).
     Ordinary formwork in Qwen Code is unchanged. Test: `only-the-validated-harnesses`.
   - macOS keeps the identity checks Linux has, by other means:
     - `lsof` of the one process and port, for the listener and for formwork's connection;
     - `ps` for the owner;
     - the process's start time from the JDK.

     A pid reused, another process on the port, nothing listening and a restart on the same
     port all withdraw the grant. These are tested automatically on GitHub's macOS runners.
     macOS is described as experimental and automatically tested, not as validated in
     interactive harness sessions. The table is in attach.md, "Platforms".

**Out of scope, as R0 deferred them** (D9–D11): agent-controlled loading, lifecycle
authorization, automatic reloading, restart following, dependency and classpath changes, and
application resets. Obvious direct calls of these kinds, and calls that end the JVM, are
refused, as safeguards against accidents. This is not a sandbox, and arbitrary Clojure can
still do any of it. The project owns its loader, state, dependencies and lifecycle. Attached
evaluation is there to investigate the application, not to take it over.

**The release's own checks.**
- A third, focused security review of these decisions found three low defects (D1–D3 in
  loop-security-review.md), all fixed with tests: the reader check's gaps, exact form text,
  and deep nesting.
- `formwork doctor` and the MCP server no longer load attached evaluation's code where it is
  not used. In 0.5.0's release candidate, `doctor` was 11–15 ms slower than 0.4.1 for that
  reason **[measured]**.
- The final runs with real harnesses and the local model are in examples/attach/README.md
  ("The final runs"). The research plan's four arms are covered by
  `the-four-arms-of-the-research-plan`.

## R0b. Readiness for 0.5.0 (2026-12-14)

*Superseded by R0c and the release; kept as the assessment the owner reviewed.*

**Ready for the owner's review, not for publication.** Publishing 0.5.0 is not authorized, and the
branch is not merged into main. The version string is still 0.4.1. The CHANGELOG lists the work
as "Unreleased".

What stands:
- **Implemented and tested** (unit, end-to-end and Pi suites; CI on Linux, macOS and Pi):
  - D1–D4, D6–D8, D12–D17, and D5 without the future-sessions opt-in;
  - the obvious-call refusals of D9 and D10;
  - the 8 findings of the independent review, and what a second review of the fixes found,
    fixed with regression tests.
- **Tested against real servers:** nREPL 1.5.1 with cider-nrepl 0.58.0, nREPL 1.8.0 and Babashka's
  server, on Linux by hand and in CI, and on macOS in CI.
- **Tested with real harnesses and a real model:** Claude Code 2.1.346 and Pi 1.9.1, with the
  local Qwen model, on conj-2026 and parens-to-production. Every scenario of the validation plan
  was run ([examples/attach](../examples/attach/README.md)).
- **Measured** (medians):
  - one call of one form, on Linux: 16–26 ms (about 132 ms with cider-nrepl);
  - one call of one form, on macOS in CI: 36–106 ms (197–271 ms with cider-nrepl), over three
    runs on GitHub's shared machines;
  - the identity check: 2–4 ms on Linux, 8–21 ms on macOS in CI;
  - the hooks with the tool off: unchanged from 0.4.1.

Open before a release:
1. The owner's review of the branch and of this record.
2. **macOS** has been exercised only by CI, never by hand or with a harness on a Mac. Either that
   is the stated support level, or a manual run on macOS comes first.
3. **Qwen Code**: its session identification works like Claude Code's **[tested]**, but this
   branch has no Qwen Code adapter, and attached evaluation was not run there.
4. **One model:** all real-model runs used the local Qwen model. Behaviour with other models
   (retries after a refusal, use of the scratch namespace) is not observed.
5. **Benefit is not measured.** The runs show that the mechanism works and that its refusals
   hold. Whether agents get more accurate or developers faster is research arm C–D's question,
   and it was not run.
6. Release mechanics, once authorized:
   - the version, release notes and coordinates;
   - the GitHub Release page, the owner's manual step.

Decisions left to the owner:
- **D5's opt-in** for a project's future sessions: build it, or drop it for good.
- **Delimiter repair** before attached evaluation (as in `clj_eval`, and stated in the label), or
  refuse unbalanced code instead.
- **Pi's dialog** as an admission path (a safeguard against accidents, not proof of a person),
  or terminal admission only.
- **A project's `.mcp.json`:** accept `formwork mcp --tools attached-eval` from it (Claude Code
  asks to approve the server), or also require the user's own configuration.
- **D9–D11** stay deferred: separate authorization for loading, lifecycle and restarts.
- **A Qwen Code adapter**, and macOS's support level.

## R1. What was reassessed, and what changes

Part I is the reassessment of 2026-12-14 against formwork 0.4.0 as released. It is what the
review decides on. Part II, from "Summary" on, is the revision of 2026-12-13, kept as the
detailed reference; where Part I changes it, Part II says so in place.

**Inputs:**
- **0.4.0 as released** ([loop-design.md](loop-design.md), [loop-protocol.md](loop-protocol.md)):
  - runtime headers with pid and start time, and runtimes that are live, ended or uncertain;
  - the session registry;
  - attribution of loads by content hash;
  - delivery of pointers with the developer's next message;
  - `formwork trust`;
  - Stop's bounded continuation.
- **The security and reliability review** ([loop-security-review.md](loop-security-review.md)),
  and the M1 race, now also seen in real sessions (DESIGN.md §8, "the live loop in real
  sessions").
- **The two application integrations** (`examples/loop`). Both projects pin nREPL 1.5.1 with
  cider-nrepl 0.58.0, in aliases of their own: conj-2026's `:nrepl`, parens-to-production's
  `:repl` on port 7888. parens-to-production's `.mcp.json` also points clojure-mcp at that port
  **[read]**. The facts of Part II were tested against nREPL 1.8.0 only.
- **The stale-definition case** (loop-design.md §4) and its fixture
  `report/test/formwork/stale_test.clj`.
- **Checks made for this reassessment:**
  - Claude Code 2.1.346 starts an MCP server with `CLAUDE_CODE_SESSION_ID` in its environment
    **[tested]**.
  - Claude Code's permission rules name MCP tools one by one (`mcp__<server>__<tool>`) or a
    whole server (`mcp__<server>__*`) **[read: code.claude.com/docs/en/permissions]**.
  - Interactive Claude Code fetches a server's tool list again when the server says it changed
    **[read: code.claude.com/docs/en/mcp]**.
  - Pi 1.9.1's extension interface has a `confirm(title, message)` dialog and an active tool set
    **[read: its type definitions]**.

**What changes** (each decision is in R2 and R3):
1. **Attached evaluation gets a tool of its own.** This reopens "one more backend, no new tool".
   Harnesses grant permissions by tool name, so reusing `clj_eval` would carry an "allow" given
   for formwork's disposable REPL over to the developer's process.
2. **Identity comes from the operating system first.** On Linux the kernel's socket tables tie
   the endpoint to a process before anything is evaluated. The identity expression becomes a
   consistency check after the grant; it no longer establishes identity.
3. **Selection reuses Step 0's root rule.** It needs no classpath probe in the first version: a
   call uses one granted runtime, which the call must name when more than one is eligible.
4. **How the person grants is made consistent.** The earlier text required a terminal and also
   offered `/formwork:attach`, which runs without one.
5. **A smaller first version** (R4). It has:
   - no `:agent` loading level;
   - no lifecycle authorization, so lifecycle operations are always refused;
   - no restart following;
   - no stall diagnostics.
6. **Outcomes are classified by what is known to have run** (R7), and every result is labelled
   as an observation of one runtime (R8).

**What does not change:**
- the policies above;
- the scope: the developer's flow, not the worker;
- formwork never loads, reloads, restarts or terminates anything in the developer's process;
- loopback only;
- no new dependency;
- the research-backed defaults: `clj_eval` stays off, and formwork's own REPL keeps its automatic
  reload.

## R2. Decision table

*(The proposal as reviewed. The decisions taken are in R0: D5 and D14 were changed there, and
D3, D6 and D12 got conditions.)*

"Developer" means the decision needs the developer's input. The others are implementation
details, recorded here so that the review can see them. Old numbers refer to Part II §11.

| # | question | recommendation | developer | defer |
|---|---|---|---|---|
| D1 | the same tool as managed evaluation, or a tool of its own? (reopened) | a tool of its own, `clj_attached_eval`, with `clj_eval`'s parameters and the same code path | yes | no |
| D2 | what counts as the person's grant? (reopened) | first version: `formwork attach` in a terminal, confirmed on that terminal. Later: Pi's `/formwork attach` with Pi's confirmation dialog, and Claude Code's `/formwork:attach` in two steps with a fingerprint | yes | the harness commands |
| D3 | where does identity come from? (reopened, old 10) | Linux: the kernel's socket tables and the process's start time, before any evaluation. macOS: the server's own answer, so policy 12 applies | no | a targeted `lsof` check on macOS |
| D4 | which runtime, when several are eligible? (old: by classpath) | eligible means granted, live, and with a root related to the session's (Step 0's rule). The call names one (`runtime`), or fails and lists them | no | mapping by `ns` |
| D5 | does a grant cover every agent session on the project? (new) | yes, as policy 2 says (project and runtime). Each call names its session in the result and the log | yes | restricting a grant to one session |
| D6 | which agent session is calling? (new) | Claude Code: `CLAUDE_CODE_SESSION_ID`. Pi: `--session`, as for hooks. Otherwise an unknown session, said so. The session id is used for attribution and cleanup, never for authorization | no | no |
| D7 | how long does an nREPL session live? (old 1) | one call | no | — |
| D8 | the default namespace (old 2) | a scratch namespace per agent session | no | — |
| D9 | may the agent load project files (`:agent`)? (old 7) | not in the first version: `:none` only, with loading forms refused as a guard against accidents. Whether `:agent` is needed waits for experiment arms C and D | yes | yes |
| D10 | lifecycle authorization (policy 8) | not offered in the first version, so lifecycle operations are always refused | confirm | yes |
| D11 | following restarts (policy 6) | not in the first version | no | yes |
| D12 | concurrency (old 5) | one formwork evaluation at a time per runtime, across agent sessions. Other clients are never interrupted or waited for | no | — |
| D13 | the tool when there is no grant (new) | listed only when enabled in `:tools`. Without a usable grant it answers "not attached" and names no port. Hiding it until a grant exists is a later refinement | no | the hiding |
| D14 | evaluation observations in the loop's event files? (new) | no: in the result and the evaluation log only | no | yes |
| D15 | Babashka REPLs (old 15) | allowed, with "a loop cannot be stopped" in the header | no | — |
| D16 | `doctor` before a grant (old 11, changed) | reads the port file and the kernel's facts, and does not connect. `formwork attach`, the person's command, may send `describe` before asking | no | — |
| D17 | Pi, which has no permission prompts (old 13) | the grant, plus Pi's confirmation dialog on the first attached call of each Pi session | yes | it can follow D2 |
| D18 | the release vehicle | a minor release (0.5.0): experimental, off by default | yes | — |

**Settled, not reopened:**
- no fallback to another runtime (old 3);
- grant scope, expiry and renewal (old 4; policies 2–6 and 12);
- lifecycle operations need their own authorization (old 6);
- Step 0 (old 16).

**Deferred as before:**
- ClojureScript REPLs (old 8);
- remote hosts, TLS and Unix sockets (old 9);
- a terminal check for `formwork trust` (old 12, a separate change);
- CIDER operations (old 14);
- workers in the flow (old 17).

## R3. The decisions in detail

**D1. A tool of its own.**
- **Why it matters.** Claude Code and Qwen Code ask before an MCP tool call unless the user
  allowed that tool. Rules name a tool (`mcp__formwork__clj_eval`) or a whole server
  (`mcp__formwork__*`) **[read]**. A developer who allowed `clj_eval` for formwork's disposable
  REPL would, after `formwork attach`, have allowed evaluation in their own process without being
  asked again. The model also needs to tell the two apart: one REPL is fresh and reloads, the
  other holds the developer's live state.
- **Alternatives:**
  - the same tool, with the runtime chosen by the grant (Part II);
  - the same tool with a required `target` parameter, which still inherits the permission;
  - a tool of its own;
  - a separate MCP server for attached evaluation, which also escapes a server-wide rule, at the
    cost of a second server entry.
- **Recommendation:** a tool of its own, `clj_attached_eval` (the name is open), with
  `clj_eval`'s parameters plus `runtime` (D4), through the same `formwork.eval` path. Pi
  registers it as a separate tool too. `clj_eval` stays the managed REPL only.
- **Complexity and developer experience.** One more tool definition, and no new logic. Agents
  see two tools when both are enabled; the descriptions say which REPL each reaches. The brief's
  "no extra agent tools unless strictly necessary" is met: no other mechanism keeps the
  harness's prompt meaningful.
- **Security and reliability.** It protects against a carried-over per-tool rule, not against a
  server-wide `mcp__formwork__*` rule. The docs and `formwork attach` say so.
- **Defer:** no; it shapes stage 3.

**D2. The person's grant.**
- **Why it matters.** The grant is the only consent formwork records. Part II asked for a
  terminal (§6, rule 5) and also offered `/formwork:attach`. Claude Code runs a command's `!`
  line without a terminal: in 2.1.346, `tty` there said "not a tty" **[tested]**. That is how it
  runs `/formwork:trust` today.
- **Alternatives:**
  1. terminal only;
  2. a harness command treated as the person's act. Claude Code's
     `disable-model-invocation: true` keeps the model from invoking it, but not from running
     `formwork attach` through Bash with the same flag;
  3. two steps: the command shows the kernel's facts and a fingerprint of the identity, and a
     second call with that fingerprint grants. A changed process changes the fingerprint;
  4. Pi's `confirm` dialog.
- **Recommendation:** the first version has 1 only. 4 follows for Pi, and 3 for Claude Code.
  Every grant records how it was given.
- **Complexity and developer experience.** A terminal is the least code, and the developer
  already has one: they started the application there. Each restart asks again (policy 5): one
  command, a few seconds.
- **Security and reliability.** An agent with shell access as the same user can pass any check,
  a terminal check included (a pseudo-terminal), and can write the grant file. The check guards
  against accidents. Against a hostile agent the boundary is the harness's permission for shell
  commands and the operating-system user (R9).
- **Defer:** the harness commands, yes.

**D3. Identity from the kernel.**
- **Why it matters.** A port file, a runtime header and the server's own answers are all claims
  that any process of the same user can make.
- **Alternatives:**
  - the identity expression alone (Part II §4, with the Linux owner check added);
  - the kernel's facts first;
  - on macOS, `lsof -a -p <pid> -iTCP:<port> -sTCP:LISTEN`. That is a lookup of one process and
    one port, not a search for listeners, but it is untested here.
- **Recommendation:** on Linux, before connecting:
  - the listening socket for the loopback port in `/proc/net/tcp` and `tcp6`: its owner uid and
    inode;
  - that inode among `/proc/<pid>/fd` of one candidate pid: a live runtime header's pid related
    to the session, or the pid the grant names;
  - that pid's start time (`ProcessHandle`);
  - its working directory (`/proc/<pid>/cwd`) and command line, both shown to the person.

  When no live header names a candidate (the process does not report), `formwork attach` asks
  the person for the pid (`--pid`) instead of scanning processes. Whether looking up one known
  inode among the user's own processes would count as the excluded search for listeners is left
  to the review.

  After connecting, the accepted connection's own socket can be checked among that process's
  files too, which ties this connection, not only the port, to the process (**[hypothesis]**:
  the kernel may show the socket only once it has been accepted; stage 2 tests it). The identity
  expression (Part II §4) runs after the grant only, to cross-check `user.dir` and the
  formwork-report runtime id (`(formwork.report/status)` when that namespace is loaded). A
  mismatch fails the call. On macOS, policy 12 applies.
- **Complexity.** About 80 lines of `/proc` parsing, next to `proc.clj`'s readers.
- **Security and reliability.** It establishes "the process listening here is the process
  granted". It does not establish "this is the application the developer means": the person
  decides that from the facts shown. Any change fails conservatively.
- **Defer:** the macOS lookup, yes.

**D4. Selection.**
- **Recommendation:** eligible runtimes are the granted ones whose process is live and whose
  root (the port file's directory) is related to the session's root, as in loop-protocol.md §2.
  - One eligible runtime is used.
  - With several, the call must pass `runtime` (the short id or label shown in the header and in
    `doctor`); otherwise it fails and lists them.
  - None: the call fails, saying why (not attached, expired, restarted).
- **Why:** it reuses a rule developers already meet in the loop, and needs no evaluation to
  map namespaces to modules.
- **Cost:** in a monorepo with a REPL per module, an agent at the root names the runtime.
- **Defer:** mapping by `ns` and the classpath (Part II §4), yes.

**D5. One grant, every agent session.**
- **Why it matters.** Part II's lesson 2 said a grant "belongs to one agent session". Policy 2
  scopes it to the project and the runtime. Sessions are short and grants last up to seven days.
- **Alternatives:**
  - every session of this user related to the project (policy 2 as written);
  - the sessions named at grant time;
  - a new grant per session.
- **Recommendation:** the first. Each result and log line names its session, and `doctor` lists
  the sessions that evaluated.
- **Developer experience.** One grant serves the developer's agents for a day's work.
- **Security.** A new agent session, a sub-agent included, can evaluate without a new prompt,
  where the harness's prompt allows it. Restricting to named sessions is deferrable and adds
  one field to the grant.

**D6. The calling session.**
- In Claude Code the MCP server reads `CLAUDE_CODE_SESSION_ID` **[tested: present in 2.1.346]**.
  That it equals the hooks' `session_id`, and what happens after `/clear` or a resume, is
  checked in stage 3 **[hypothesis]**: Claude Code's per-session directory carried the same id.
- Pi's extension passes `--session`, as its hooks do.
- Qwen Code and a shell get "unknown session" and a scratch namespace per process, and the
  result says so.
- Ownership decides attribution and cleanup only: who may evaluate is the grant's business.

**D7, D8, D12, D15, D16** keep Part II's recommendations; D16 is changed as in the table.

**D9. The `:agent` level.**
- **Why it matters.** Both example projects have loaders that a plain `require :reload` would
  undo (Part II §5).
- **Recommendation:** leave `:agent` out of the first version. Loading forms are refused at
  `:none`, as a guard against accidents, and the project's loader reports what it loaded.
- **Developer input:** whether `:agent` is wanted at all. Arms C and D of experiment 1 can
  inform it.

**D10. Lifecycle authorization.** Not offering `--allow-lifecycle` in the first version keeps
policy 8: the authorization exists only as a refusal. Reset, refresh, start, stop and `add-lib`
calls are refused, and the answer names the developer. It is a textual check, best effort.

**D13. Without a grant.**
- The tool is off unless `:tools` enables it, as `clj_eval` is.
- When enabled without a usable grant it answers "not attached: the developer allows this with
  `formwork attach`". It names no discovered port: the agent cannot grant, and a hint would
  invite it to look.
- Claude Code (its tool list can change) and Pi (its active tool set) could hide the tool until
  a grant exists: a refinement for later.

**D14. Where observations live.** In the result's label (R8) and in the evaluation log (0600).
No new event type, and no evidence store. Revisit when experiment 1 needs more than the log.

**D17. Pi.** Pi asks for no permission, so the grant would be the only gate. Pi's `confirm`
dialog before the first attached call of each Pi session restores a per-session question. Needs
the developer's view: it is one dialog per session.

**D18. Release.** New functionality means a minor release (RELEASING.md): 0.5.0, experimental,
off by default, after stage 4.

## R4. The minimal vertical slice

| step | who | how | in 0.4.0? |
|---|---|---|---|
| 1. point | the developer, in the project's inspector | `report/pointed!` | yes |
| 2. ask why | the developer, in the harness | a prompt | — |
| 3. the agent receives the address | formwork's prompt hook | Step 0 | yes |
| 4. authorized evaluation | the agent: `clj_attached_eval` | the grant, the identity check, the client | **new** |
| 5. find the source | the agent | the address's file and line, `clj_outline`, reading | yes |
| 6. modify it | the agent's edit tool | formwork's repair and lint | yes |
| 7. the project's loader loads it | the project's watcher | `report/load!` | yes |
| 8. the correlated load outcome | formwork's edit hook | matching by content hash | yes |
| 9. did the behaviour change? | the agent evaluates again, or the developer looks | the observation label names the runtime's load before it (R8) | **new: the label** |

**New code** (estimates):
- `formwork.nrepl`: the client, about 300 lines, on Babashka's built-in bencode.
- `formwork.attach`, about 250 lines:
  - the grant store, `formwork attach` (with `--off` and `--status`), and expiry;
  - identity: the kernel's facts on Linux, the server's answer elsewhere.
- About 300 lines across:
  - `formwork.eval`, routing;
  - `clj_attached_eval` in the MCP server and the Pi extension;
  - the scratch namespace;
  - the textual refusals: ending the process, lifecycle, loading forms, definitions elsewhere;
  - bounds and outcome classes (R7);
  - the evaluation log;
  - the observation label.
- `doctor`, about 50 lines.

**Not in the slice:**
- lifecycle authorization, `:agent`, restart following;
- stall diagnostics and the detection of evaluations left running (Part II §7);
- the harnesses' grant commands;
- CIDER operations, ClojureScript, Unix sockets;
- module mapping by classpath.

There is no new server, daemon, loader, inspector, tracer, database layer, lifecycle manager or
dependency.

**Managed and attached evaluation stay apart:** separate tools, separate descriptions, a header
on the first result, separate `doctor` lines, and a log for attached evaluation only.

## R5. What Step 0 provides, and what it does not

| Step 0 mechanism | reused for | not enough for |
|---|---|---|
| runtime header: id, pid, start time, root, host, watching | which reporting process belongs to the project (the root rule); "the same process?" (start time); a restart means a new id; naming one runtime in both load outcomes and evaluation observations | authenticating an endpoint: any process of the same user can write a header, and the header names no port |
| liveness: live, ended, uncertain | checking at each call that the grant's process still runs | an uncertain process is not used (policy 12) |
| the session registry | the sessions on the project; cleaning up the scratch namespaces of ended sessions; the session's label in the header | knowing which session calls the tool (D6) |
| attribution by content hash, load events | steps 7 and 8 unchanged; the "after its load of" line (R8) | — |
| delivery of pointers | steps 1 to 3 unchanged | — |
| `formwork trust` (by content, in a user-level store) | a later `:agent` from `.formwork.edn`; the pattern for `attach.edn` | consent to attach: trusting a file is not a grant (Part II §6, rule 2) |
| Stop's bounded continuation | unchanged; attached evaluation never blocks Stop and is never run by a hook | — |
| `proc.clj`'s `/proc` readers | the socket tables | — |
| managed `clj_eval`: rendering, limits, repair notes | the result's format, the limits' values, the parameters | the safeguards that depend on owning the process (Part II §1) |

**Does a reporting runtime's identity authenticate an nREPL endpoint? No.** A header is a
claim by a process of the same user. So is a port file, and so is anything the server answers.
On Linux one thing can be established from the kernel: the socket listening on the port is among
the open files of process P, and P started at time S. When P and S equal a live header's pid and
start time, the process that serves the endpoint is the process that reports. Its load outcomes
and its evaluation observations then name one runtime.

That still does not prove that P is the application the developer means. A header can be forged
to name P, and P can be any program of the same user. That is why the person grants after
seeing the kernel's facts about P (its command line and working directory), and why a change of
P or S withdraws the grant. On macOS the relationship cannot be established without the process
searches that stay excluded. Identity there rests on the server's answer, and policy 12 applies.

## R6. Runtime identity and selection

| question | how formwork determines it | when it cannot |
|---|---|---|
| which runtime belongs to the project or module | Step 0's rule: the runtime's root and the session's root are the same directory, or one contains the other. For an endpoint whose process does not report, the port file's directory, which on Linux must equal the process's working directory | unrelated or uncertain: not eligible |
| which endpoint belongs to that runtime | `.nrepl-port` with the checks of Part II §4 (a regular file, small, not tracked by git, inside the repository). On Linux: the port's listening socket on 127.0.0.1 or ::1, its inode among the runtime pid's open files, and the start time compared | macOS: the server's answer only (policy 12) |
| which runtime is authorized | an entry in `attach.edn`: the canonical root, the port file, pid, start time, whether verified, when granted, when it expires, how it was granted | no entry, expired, or a different identity: not authorized |
| whether it is still the same process | at every call: the process is alive with the same start time, and the port's socket is still its own. On Linux, after connecting, the accepted connection's socket too (D3) | changed: the grant is withdrawn and the call fails |
| whether several runtimes are eligible | the call's `runtime` argument names one; without it the call fails and lists them | never chosen silently |
| whether it restarted | a new pid or start time (and a new runtime id): withdrawn. The developer runs `formwork attach` again | — |
| whether evidence belongs to it | load events carry the runtime id. An observation names the same id when the endpoint's process is a live header's, and otherwise pid and start time only | — |
| which agent session owns an evaluation session | D6. formwork records its nREPL session id with the agent session in the state directory before `eval`, and removes it after `close` | unknown session: a scratch name per process, said so |

A port number or a `.nrepl-port` file alone never proves identity. The file is checked, the
kernel resolves the port to a process (on Linux), and that process is compared with the grant.
Any mismatch fails the call, withdraws the grant, and uses nothing else.

**Monorepos and several processes:**
- **One REPL at the monorepo root, an agent in a module:** eligible (nested roots).
- **A REPL per module, an agent at the root:** both eligible, so the call names one.
- **Two REPLs in one module** (a development JVM and a test JVM): the port file names one; the
  other is not found, because nothing searches.
- **The application in one JVM and nREPL in another process:** the port belongs to the server's
  process. If that process does not report, no runtime id is linked, and observations name the
  pid and start time.
- **nREPL embedded without a port file:** `formwork attach --port N`, the person's choice, with
  the same kernel check.
- **A stale port file after `kill -9`:** nothing listens, and the call is refused. If another
  process now listens there, its pid and start time are not the grant's.
- **A reused pid:** another start time, so the runtime counts as ended.

## R7. Evaluation semantics

| situation | behaviour |
|---|---|
| scratch namespace | `formwork.scratch.<8 hex digits of the session id>`, created at the session's first call with `clojure.repl` and `clojure.pprint` referred; the default when `ns` is absent |
| creating and cleaning up nREPL sessions | one cloned session per call, closed at its end, also after an error. Its id is recorded before `eval`, so that the next call closes a session left by a client that crashed, after checking `ls-sessions` (Part II §5) |
| repeated evaluations | definitions persist (vars are global); `*1` and `*e` do not, because each call has its own session |
| namespace context | `ns` must name a loaded namespace: formwork never `require`s one. At `:none`, a definition there is refused |
| output limits | values are bounded by nREPL's print options and quota (100 items, depth 10, 3,000 characters). Output to `*out*` and `*err*` stops being collected at 12,000 characters; formwork then interrupts its own evaluation and says so |
| deadline | a client-side wall clock, 30 s by default and 600 s at most. At expiry, `interrupt` with formwork's own session and message id, then up to 6 s for the answer |
| interrupt | only formwork's own (session, id). Never another client's, never by closing other sessions |
| connection loss | outcome "connection lost": unknown whether it ran, and it may still run. Never retried |
| exceptions | forms are sent one at a time; after a form throws, the rest are not sent, and the answer lists them |
| concurrent clients | the developer's and other tools' sessions run alongside; formwork never waits for them or interrupts them. One formwork evaluation at a time per runtime (a lock file; a second call waits up to 10 s) |
| partial results | the values and output of the forms that completed are returned, with the outcome of the one that did not |
| what keeps running after an interrupt | the session's thread, if it ignored the interrupt; and futures, threads and I/O it started. The answer says so, and a later call's header repeats it |
| revocation | `formwork attach --off` deletes the grant. Every call that starts afterwards fails; a call in progress keeps its own deadline |

**Outcomes**, by what is known to have run:

| outcome | meaning | did code run? | the agent is told |
|---|---|---|---|
| refused | not sent: no grant, a changed identity, unbalanced code, a refused form | no | why, and what the person can do |
| not connected | the connection was refused, or no nREPL answered | no | that nothing was evaluated |
| completed | every form returned | yes, to the end | values and output |
| exception | a form threw; later forms were not sent | up to the throw; effects before it stand | the message, the location, the forms not sent |
| interrupted | deadline or output cap, and nREPL confirmed the interrupt | partly; what it started may continue | that effects so far stand |
| unconfirmed | deadline, with no confirmation within 6 s | unknown; it may still be running | "may still be running in the developer's REPL; formwork cannot stop it; do not retry" |
| connection lost | the connection broke after `eval` was sent | unknown | as for unconfirmed |

No outcome is retried automatically. A deadline ends formwork's wait. It never guarantees that
execution or its side effects stopped.

## R8. Evidence

The five levels of loop-design.md §4 stay as they are. An attached evaluation gives level 3,
observed live behaviour, for one runtime at one moment. It does not give level 2 for a revision:
only the project's loader report does. Nor does it give level 4 or 5.

**The observation label**, the first lines of every attached result (an example):

```
;; observed in the developer's REPL: runtime r29e3be40 (hot-reload, pid 2118087, started 05:36:54),
;; nREPL 1.5.1, ns formwork.scratch.3e2e96b0, session 3e2e96b0, 05:41:07, 38 ms;
;; after its load of src/myapp/web/views.clj (your edit, loaded 05:40:31); identity verified (Linux)
```

It names:
- the project's runtime instance: runtime id, loader, pid and start;
- the agent session;
- the namespace;
- the time and the duration;
- limitations: cut output, an interrupt, unverified identity, a Babashka REPL that cannot stop a
  loop.

The operation itself (the code's hash and its first 500 characters) is in the evaluation log.
(Superseded by D14: the log holds no code; R0a.)
"After its load of" lists that runtime's latest load reports for the session's current
revisions, from Step 0's state, which needs no evaluation. It tells the agent whether the
observation came after its change loaded, which is the question of step 9.

**What it is not:**
- not *verified*;
- not evidence that a fresh process would load the project;
- not evidence that removed definitions are gone;
- not an unchanged view: an evaluation may itself change what it observes.

**Stale definitions.** The fixture stays the reference. An attached evaluation can show that
`a/wrap` is still in the process, as an observation; formwork removes nothing. Whether agents
make use of such observations is a research question (loop-design.md §16, open 1;
loop-research-plan.md §8).

There is no evidence framework: an observation is text in the result and a line in the log.

## R9. Threat model for attached evaluation

**Attached arbitrary evaluation is not a sandbox.** The operating-system user is the security
boundary.
- **What formwork guarantees** applies to its own code paths, the tool and `formwork eval`:
  - they evaluate only with a grant, only on loopback, and only in a process that passes the
    identity check;
  - they never evaluate from a hook;
  - they never signal or end the developer's process;
  - they never interrupt or close what is not their own.
- **Everything else is a safeguard against accidental interference by a well-meaning agent.**

| threat | guaranteed (formwork's own paths) | safeguard (best effort) | not protected |
|---|---|---|---|
| wrong runtime, stale port file | the grant is checked against the kernel's facts at every call (Linux); a mismatch fails, with no fallback | macOS: the server's answer, and grants for one process only | on macOS, a process of the same user that takes the port and answers as the old one |
| reused pid | start times compared | — | a system without start times gives *uncertain*: not used |
| forged reports | reports never authorize; identity comes from the kernel, not from headers | — | a forged header can still mislead the evidence the agent reads, as in 0.4.0 |
| untrusted configuration | `.formwork.edn` cannot grant, name a host or port, or allow lifecycle operations; port files tracked by git or linking out of the repository are refused | — | — |
| arbitrary code execution | only after a grant, through the tool or `formwork eval` | refusal of ending, lifecycle and loading forms (textual) | any code the agent sends: that is the feature |
| credentials | — | the grant's text says that results go to the model's provider | `System/getenv`, configuration values or tokens printed into a result. No redaction is promised |
| mutable state, database connections, external services | — | a scratch namespace against clashing names; nothing is retried | writes, messages and deletions the agent's code makes |
| effects after a deadline | only formwork's own evaluation is interrupted; the outcome says unknown | — | threads, futures and writes still in flight |
| other developers and agents at the same time | formwork touches its own sessions only; one formwork evaluation at a time per runtime | a scratch namespace per session; the log names each session | races with the developer's own evaluations and other clients (clojure-mcp) |
| prompt injection through results | results are bounded and labelled as observations, data and not instructions | — | a model that follows instructions found in application data |
| lifecycle operations | not authorized in the first version | refused by a textual check | indirect or wrapped calls |
| disclosure | the log is 0600 in the state directory; grants are kept outside repositories | — | what reaches the model's provider |
| other users on the machine | loopback only; on Linux a listener owned by another uid is refused | — | other users connecting to the developer's nREPL themselves: nREPL has no authentication, and its port files are world-readable |
| the agent granting itself | `formwork attach` refuses without a terminal | — | an agent with shell access as the user: it can write `attach.edn` or connect itself. The boundary is the harness's permissions |
| a permission carried over | a tool of its own (D1) | the docs advise against `mcp__formwork__*` allow rules | a server-wide rule given earlier |

## R10. Test strategy

**Deterministic tests**, with no model, on Babashka.

**Fixtures:**
- the scripted fake server of Part II §9;
- `bb nrepl-server`;
- JVM nREPL 1.8.0;
- **JVM nREPL 1.5.1 with cider-nrepl 0.58.0**, what both example projects run. Part II's facts
  were tested on 1.8.0 only, so the probe of Appendix A is repeated on 1.5.1.

| area | tests | needs a real server? |
|---|---|---|
| discovery and authorization | no grant means no connection (the recording fake receives nothing); `.formwork.edn` cannot grant; `formwork attach` without a terminal refuses; `--off`; expiry at 7 days (clock injected) | fake |
| identity (Linux) | the listening socket's inode found among a real JVM's files; a listener of a second user refused; a header whose start time differs is ended; the accepted connection's socket checked (D3) | yes: JVM, two users |
| restarts | restarting the REPL on the same port file withdraws the grant; the next call fails and nothing else is used | yes |
| several REPLs, monorepos | two eligible runtimes: without `runtime` the call lists both; with it, the named one; unrelated roots are not eligible | bb ×2 |
| concurrent sessions | the developer's long evaluation and the agent's both finish, and the developer's is never interrupted; two agent calls: the second waits; clojure-mcp-like traffic in a third session is untouched | JVM |
| revocation | `--off` during a call: the call completes within its deadline, and the next fails | fake |
| success and failure | the outcome classes of R7, each reproduced; exceptions with the remaining forms not sent | fake, JVM |
| timeouts and interrupts | sleep and promise interrupted; a busy loop is *unconfirmed* or *interrupted*, and the server's pid and start time are unchanged; Babashka reports that it cannot stop | JVM, bb |
| bounded output | `(range)`, a huge map, a printing loop: bounded, the cut said, the evaluation interrupted | JVM, bb |
| connection loss | the fake drops after `eval`: "connection lost", and exactly one `eval` is received | fake |
| preserving developer state | `user` vars, an application atom and `*ns*` unchanged; `ls-sessions` before equals after; no `formwork.*` namespace besides the scratch one; the port file byte for byte | JVM, bb |
| optional capabilities missing | no `interrupt` in `describe`: a deadline means "stopped waiting"; no cider operations: plain errors | fake |
| Babashka without Java | the suite against `bb nrepl-server` with only `bb` on the `PATH` | bb |
| hooks never evaluate | after-edit, after-command, Stop and SessionStart with a grant in place: the recording fake receives nothing | fake |
| the observation label | after a `:load/finished` of the session's revision, the label names it; for an endpoint whose process does not report, pid and start only | bb |
| the tools | `clj_eval` never reaches an attached REPL; `clj_attached_eval` without a grant says "not attached" and names no port | fake |
| stale definitions | with the stale fixture loaded, an attached evaluation sees `a/wrap`, and formwork removed nothing | bb |
| Linux and macOS | everything on both, except the kernel identity tests (Linux only); on macOS the policy-12 path | — |

**Scenarios in a real harness** (Claude Code and Pi, the local model, an unprivileged user;
each a demonstration, not a measurement):
- **H1:** the slice of R4 on conj-2026, in Claude Code.
- **H2:** the same in Pi.
- **H3:** a restart of the application: refused, then attached again.
- **H4:** two agents, one grant, two scratch namespaces.
- **H5:** revocation in the middle of a session.
- **H6:** a runaway loop: *unconfirmed*, and the developer's JVM left alone.

## R11. Real-project validation plan

Both projects run in local copies, as an unprivileged user, with the `examples/loop` patches and
formwork-report from the released git dependency. The upstream repositories are not changed.

**conj-2026 at 78d75fc:**
- Start it with the project's own alias: `clojure -M:dev:nrepl` (nREPL 1.5.1 and cider-nrepl).
- The "developer" evaluates `(user/start!)` through a session of their own (a scripted client).
  The watcher and the application then run in the JVM that serves nREPL and reports.
- **Checks:**
  - identity verified, and the runtime id linked;
  - the agent's evaluation in its scratch namespace reads the application's data;
  - `(require 'demo.ui.views :reload)` is refused;
  - the views keep their `data-src` attributes;
  - the evaluation log shows that formwork sent no load;
  - `ls-sessions` before equals after, and the developer's session is unaffected;
  - a restart is refused until `formwork attach` runs again.

**parens-to-production at 409213d:**
- `clojure -M:dev:repl` in a terminal (port 7888, interactive), then `(user/start!)` typed there.
- Substitutions as in DESIGN.md §8: a stand-in for the Tailwind CLI, Datomic in memory, and
  libvips installed.
- **Checks:**
  - those of conj-2026, with `data-myapp-src`;
  - once with clojure-mcp from `.mcp.json` enabled as a concurrent client: formwork never touches
    its sessions;
  - under `:dev:storm`, if it starts here, an agent evaluation does not change the recorded page
    visit.

**The slice, scripted in both projects:**
1. A Shift+click by a headless browser.
2. "Why does this element show X?"
3. The agent evaluates to find the data.
4. It edits the source.
5. The load is reported.
6. It evaluates again.

**Recorded:** the transcript, the runtime's events, the evaluation log and the timestamps.
Substitutions and anything not exercised are listed with the results.

## R12. Staged implementation plan

Each stage is a separate set of commits with its tests and documentation, reviewed before the
next. Nothing reaches `main` without review.

| stage | content | done when |
|---|---|---|
| 0 | this document: the decisions of R2 reviewed | review |
| 1 | the client and its fixtures, not exposed to agents | the suite passes on Linux and macOS, also with Babashka alone; the probe repeated on 1.5.1 |
| 2 | grant and identity: `formwork attach` (terminal), `--off`, `--status`, `attach.edn`, the kernel check, expiry; `doctor` | the identity tests pass, with a second user, restarts and stale files; nothing evaluates without a grant |
| 3 | attached evaluation: `formwork eval --attached`, `clj_attached_eval` (MCP and Pi), scratch namespaces, refusals, bounds, outcomes, the log, the label | the deterministic suite; H1 to H6 on conj-2026 |
| 4 | R11 in both projects; SECURITY.md, configuration.md, README, the adapters, CHANGELOG | the results written up; the release decision (D18) |

**Later, each reviewed on its own:**
- the harnesses' grant commands (D2) and Pi's dialog (D17);
- hiding the tool without a grant (D13);
- `:agent` (D9), lifecycle authorization (D10), restart following (D11);
- the macOS check (D3);
- stall diagnostics and the detection of evaluations left running;
- CIDER operations, Unix sockets, ClojureScript.

## R13. Research

- **Experiment 1** (loader feedback × live evaluation, loop-research-plan.md §2). After stage 3
  the four arms are a matter of configuration, with the runtime identical in all of them:
  - A against B: `FORMWORK_LOOP=off` or not;
  - C and D: `clj_attached_eval` enabled, with a grant made by the harness's setup acting as the
    developer.

  The pre-registration is unchanged. C and D run in a new batch with A and B repeated in it.
- **Experiment 2** (pointing) needs no attachment and can run on 0.4.0.
- **Further questions this design makes answerable:**
  - with attached evaluation, do agents notice a missed caller after a rename (the stale
    fixture as a task)?
  - does the observation label reduce claims that a change "is live"?
- **Counts** of calls, outcomes and refusals per run come from the evaluation log, without
  reading transcripts.
- **Demonstrations** (R10's H1–H6, R11) are reported as demonstrations, apart from measured
  productivity.

## R14. Limitations and deferred capabilities

**Limitations of the design as proposed:**
- It is not a sandbox. Credentials and data that a result prints reach the model's provider.
- Identity is verified on Linux only. On macOS a grant holds for one process, on the server's
  word. (Superseded: macOS is verified by a targeted `lsof`, tested in CI; R0a.)
- Processes of the same user, and agents with shell access, can bypass every check formwork
  makes.
- A deadline does not stop a busy loop: not in a JVM started without
  `-Djdk.attach.allowAttachSelf`, and never in Babashka.
- `*1` and `*e` do not carry from one call to the next.
- In Claude Code the session comes from the MCP server's environment. After `/clear` or a
  resume it may name the previous session **[hypothesis]**.
- The textual refusals catch obvious forms only.
- One formwork evaluation at a time per runtime. Nothing serializes against the developer.
- An observation is of one moment, and the evaluation may have changed what it observed.

**Deferred:**
- the harnesses' grant commands and Pi's dialog;
- hiding the tool without a grant;
- restricting a grant to sessions;
- `:agent`, lifecycle authorization and restart following;
- the macOS identity check;
- mapping by `ns`;
- stall diagnostics and the detection of evaluations left running;
- CIDER operations;
- ClojureScript;
- Unix sockets, TLS and remote hosts;
- observations in the event files.

---

**Part II: the design in detail** (the revision of 2026-12-13).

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
   visible to the others (policy 10: separate namespaces are not isolation). *(Reassessed in
   D5: a grant covers the project and the runtime, as policy 2 says; each evaluation names its
   session.)*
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
  `clj_eval` tool and `formwork eval` command, with the same parameters. *(Changed in D1: a tool
  of its own, `clj_attached_eval`, on the same code path, so that a harness permission given
  for `clj_eval` does not carry over.)*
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
tool. *(D1: the attached runtime is reached through `clj_attached_eval` only, on this same entry
point.)* A runtime is a description plus two operations:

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

- *(Reassessed in D3 and R6: on Linux, identity is taken from the kernel's socket tables
  before any evaluation; the expression below becomes a cross-check after the grant.)*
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

**Several REPLs.** *(D4: the first version selects by Step 0's root rule and a `runtime`
argument; the mapping by classpath below is deferred.)*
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
     *(D2: these run without a terminal, which the next rules require; the first version grants
     from a terminal only, and the harness commands follow in the forms D2 describes.)*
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

**The same tool.** *(Changed in D1: the attached runtime has its own tool, whose description is
the one below; `clj_eval` keeps the managed description.)* `clj_eval` keeps its parameters
(`code`, `ns`, `timeout`); no new tool. The description changes with the runtime. The MCP server reads it at start, and Pi at every prompt.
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

*(Extended in R10: nREPL 1.5.1 with cider-nrepl as a fixture, the kernel identity tests, the
outcome classes, the observation label and the separate tool.)*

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

*(Superseded by R12. Kept for the size estimates and the full list of parts.)*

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

*(Updated in R2 and R3; the numbers below are the "old" numbers there.)* Each with a
recommendation.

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
