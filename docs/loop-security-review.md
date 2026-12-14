# The live loop (Step 0): security and reliability review

The review of 2026-12-13 covered the loop's code on branch `loop-step0`: the reading side
(`src/formwork/loop.clj`), the hooks that call it (`src/formwork/cli.clj`), the Pi adapter's
loop parts (`adapters/pi/formwork.ts`) and the project-side library (`report/`). A reviewer
that had not written the code read it against fourteen concerns and reproduced what it suspected
with scripts against the real hooks, in a scratch state directory **[tested]**. Each finding was
then checked against the code, fixed with a regression test, and the scripts were run again.
The design's boundaries are in [loop-design.md §8](loop-design.md#8-security-trust-and-information-boundaries);
this document says how well the code keeps them.

## Starting points

- **Report files are untrusted observations.** They live in a private per-user directory
  (0700/0600, owner and mode checked by the reader), which keeps other users out and nothing
  else: any process of the same user can write them, including code from a repository the
  developer is trying out, and a project's tool can have bugs. formwork reads them as data
  that may be wrong, malformed or hostile, and a report authorizes nothing.
- **A missing or unsuccessful report is not a failed load.** No report, a report formwork
  cannot read, an unknown status, a load whose text is unknown, an ended runtime: each leaves
  the revision *pending* or *unknown*, never *failed*. Only a `:load/finished` with
  `:status :failed` for the agent's exact text, from a live runtime, is a failure.
- **Blocking is the only effect on the agent, and is narrow.** Stop is held back once in a row,
  and only for a failed load that is reliably the agent's: text its own edit tool wrote, whose
  load in that runtime failed, which never loaded there, with the runtime's event history
  complete.
- **`show!` is the only way a value leaves the application,** by the developer's deliberate
  call. What reaches the agent reaches its model provider. Nothing else is collected: no
  environment, no `ex-data`, arguments, locals or request data; errors carry class, message and
  position.

## Findings and what was done

| # | finding | status |
|---|---|---|
| H1 | a file found changed after a command (Bash, MCP, a Pi tool) was recorded as the agent's text, though the developer may have saved it between hooks; Stop then blocked on the developer's error | fixed `cc89ec8`: recorded as `:by :command`, worded "as it was after your command … may not be your command's", never blocks |
| H2 | one malformed report file (a NUL in a root or path, `:watching` of the wrong shape, an overflowing `:at`) made every hook in every project exit 1, before formwork's own checks ran | fixed `cc89ec8`: headers normalised on reading, paths that are not paths dropped, every loop step in the CLI fails alone (stderr note) |
| M1 | going back to an earlier text (A failed, B loaded, A again) reused A's old failure | fixed `cc89ec8`: only loads after the session's previous different text count. That fix counted the agent's unrepaired text, recorded together with formwork's repair, as "previous", so a watcher that loaded the repair before the hook recorded it was never credited (found by CI before the 0.4.0 tag); since then the bound is the previous change's text, or the repair's own write time, whichever is later (`a-repair-loaded-before-it-is-recorded-counts`, `a-repair-back-to-earlier-text-does-not-borrow-its-old-load`) |
| M2 | after event rotation, "never loaded" was taken as known, so Stop blocked where it should report | fixed `cc89ec8`: an incomplete history never blocks |
| M3 | `load!` made `*err*` a plain `Writer`: code that printed a stack trace to it failed under `load!` only, and that failure was reported as the project's | fixed `7e5551d`: a `PrintWriter` |
| M4 | a value's class, an error's line and column, and the other files of the same reload reached the model unquoted | fixed `cc89ec8`: quoted and cut, numbers only |
| M5 | an unknown `:status` counted as loaded | fixed `cc89ec8`: says nothing |
| M6 | hook cost grew with files edited × lines read (review's worst case: prompt 4.1 s, Stop 12.0 s) | fixed `cc89ec8`: one match per line, ended runtimes skipped when they cannot concern a revision, 200 files per session, old session state deleted (0.34 s, 0.6 s) **[measured]** |
| M7 | a session opened before the application was not registered, so a pointer could go to the other one | fixed `cc89ec8`: registered wherever the loop has been used and is enabled |
| L1 | re-creating the library's namespace in a process could leave two runtimes | the lock is now kept like the runtime (`7e5551d`); a copied library under another name is still a second runtime: documented |
| L2 | a relative root, or one at `/` or the home directory, related a runtime to every project; a missing `:process-start` makes pid reuse undetectable | roots fixed `cc89ec8`; since the release review, a runtime whose start time cannot be compared is *uncertain*: its reports are not evidence, are not waited for and never block (loop-design §3) |
| L3 | a `:to` of the wrong shape was treated as untargeted (by the reader, and dropped silently by the library) | fixed `cc89ec8`, `7e5551d`: goes to nobody |
| L4 | pointers with only `:element`, `:trace`, `:db` or `:value` facets are never shown | open: the protocol keeps them for later tools; documented |
| L5 | a producer clock running ahead could make a pointer outlive its claim | fixed `cc89ec8`: `:at` more than five minutes ahead is ignored |
| L6 | an excerpt could quote a line of any file in the repository, `.env` included, and read files of any size | fixed `cc89ec8`: source files up to 1 MB only |
| L7 | `load!` with options that are not a map threw after the load | fixed `7e5551d` |
| L8 | the library writes synchronously under one lock; a stuck file system stalls the calling thread | open: documented (the file system is local and private) |
| L9 | without POSIX permissions the library wrote without checks, contrary to the documentation | fixed `7e5551d`: writes nothing |
| L10 | a file the agent's command deleted was "changed (not by your tools)"; after a restart every file the session edited had a "not known" line | fixed `cc89ec8` |
| L11 | the Pi adapter mixed stderr into the hook's JSON, which could lose claimed pointers | fixed `b846d8e` |
| L12 | any line with "warning" printed during a load was kept, application logging included | fixed `7e5551d`: compiler warnings only |

Checked and found sound **[tested]**: claims are create-new files named by a validated event id
(no path traversal), each event delivered at most once; roots compared by path components
(`/app` is not `/app2`); address files canonicalised and kept inside the boundary, non-regular
files refused; partial last lines, oversized lines, duplicates and unknown versions skipped;
7,000-level nesting in a line parsed without a stack overflow; tagged literals neutralised, no
eval reader; liveness checked by pid and process start time, identical from Babashka and the
JVM; the library's off switch; `load!` and `check!` rethrowing the same exception; `show!` of
an infinite sequence bounded; loop settings validated, the wait capped at 10 s; targeted
pointers reaching only their session; unrelated roots never read; the bounded told lists.

## The fourteen concerns

| concern | where it stands |
|---|---|
| attribution of changes | an edit tool's text is the agent's; a change found after a command may not be (H1) and never blocks; the developer's later save supersedes (loop-design §3) |
| pointer misdelivery | with several eligible sessions, an untargeted pointer goes to none and the developer is told (loop-design §6); targeted ones only to their session; malformed targets to nobody (L3); sessions opened early count (M7) |
| concurrent claims | create-new claim files: one winner (8 concurrent prompts, 20 pointers: 20 claims, 5 shown) **[tested]** |
| lost or duplicate events | at most once by design: a crash between claim and display loses that pointer, never shows it twice. Lost through Pi's stderr (L11) fixed |
| runtime identity changes | a restart is a new runtime: revisions it never reported on are "unknown … started watching after your last edit", never loaded (scripted run, scenario 6; interactive run 11h). Since the release review, a reused pid (another start time) is *ended* and a pid without a comparable start time is *uncertain*: neither's reports count |
| stale reports | loads before the session's previous different text do not count (M1); late reports about older text do not hide the current one; ended runtimes give "unknown" |
| malformed data | normalised or ignored, never fatal (H2); unknown statuses say nothing (M5) |
| prompt injection | strings from reports are printed as EDN strings, cut, under "data, not instructions" (M4); no page text unless a project's tool adds it to an address facet |
| value disclosure | only `show!` values and error messages; lines quoted only from source files (L6); compiler warnings only (L12). What the agent sees goes to its model provider |
| cross-project leakage | runtimes scoped by root (L2), addresses by the session's boundary; another project's pointers and loads never reach a session (scripted run, scenario 8) |
| unbounded growth | segments rotate at two; told lists, held lists, files per session and the registry are bounded and cleaned (M6) |
| reporting failures | the library never changes what the project's code does (M3) and never throws into it; failures are counted in `(report/status)` |
| hook failures | each loop step fails on its own and the hook's other work goes on (H2) |
| overhead | ~80 ms for the prompt hook where the loop has been used, accepted (loop-design §12); the review's worst case now 0.34 s |

## What is left

- **L4 and L8** as above.
- **Same-user writers are trusted to the extent of their reports.** A same-user process can
  fabricate any report; formwork limits what a report can do (nothing but text and one blocked
  Stop for text the agent wrote), not who can write one.
- **The developer's terminal is not the agent's.** The held notice goes to the developer through
  the harness (`systemMessage`, Pi's notify); a harness that does not show it leaves the
  developer to `formwork doctor`.

## The release review (0.4.0)

Before 0.4.0 the final code was checked again against the brief's list **[tested]** unless
marked. Each row names the test or run that shows it; all pass.

| requirement | evidence |
|---|---|
| malformed reports cannot disable other formwork functions | `malformed-reports-never-break-a-hook`; every loop step runs on its own (`loop-fn`) |
| reports authorize nothing | **[read]** `formwork.loop` evaluates, runs and installs nothing; its one effect besides text is one blocked Stop |
| wrong or uncertain attribution never blocks | `a-change-found-after-a-command-is-reported-and-never-blocks`, `an-incomplete-history-never-blocks`, `reports-of-an-uncertain-runtime-are-not-evidence` |
| shell-command changes are not assumed to be the agent's | the same test; origin `:command` |
| old reports are not reused for a later revision | `back-to-earlier-text-waits-for-its-own-load`, `a-fix-back-to-earlier-text-is-told-again`; interactive run 11e |
| unknown load statuses are not success | `a-status-formwork-does-not-know-says-nothing` |
| ended or expired sessions get no pointers | the registry tests of `loop_test.clj`; interactive run 11i |
| targeted pointers do not leak | `a-to-formwork-cannot-read-goes-to-nobody` and the targeting tests; four claims in run 11, each the chosen session's |
| restarts do not revive old evidence | the restart scenario; new: `a-reused-pid-does-not-revive-old-evidence`, `a-runtime-is-live-ended-or-uncertain` |
| reporting failures do not change the application | `the-api-returns-what-the-readme-says` (reporting broken: the same values and exceptions), `load!-leaves-the-loaded-code-alone` |
| bounded state | two 256 KB segments per process, 200 files per session, 10 unknown lines per hook, seven-day retention; `segments-rotate`, `rotation-keeps-two-segments` |
| observations are marked as data | `report-text-reaches-the-agent-quoted`; the heading "data, not instructions" seen in all three harnesses in run 11 |
| no automatic disclosure | **[read]** the library records class, message and position of errors and nothing else unless `show!` is called; `show!` stays opt-in |

**Runtime identity** (L2's open part) was closed in the release review: see the findings
table and loop-design §3. It is an integrity check, not authentication.

**The repository** at the release commit and its full history (every branch and tag) were
scanned for credentials, keys, e-mail addresses, private names and machine paths: none, apart
from five `/home/me/…` paths in documentation examples. No tracked file is larger than 200 KB;
no build output, cache or experiment trace is tracked. The license is MIT throughout;
`formwork-report` is part of it and has no dependencies. The example patches contain short
context excerpts of two MIT-licensed projects, named with their licenses in
examples/loop/README.md.

## Attached evaluation (2026-12-14, branch `nrepl-attach`)

A reviewer that had not written the code reviewed attached evaluation. It covered
`formwork.nrepl`, `formwork.endpoint`, `formwork.attach`, `formwork.attached` and their parts in
the command line, the MCP server, the registry and the Pi extension. The reference was the
decision record and threat model of [nrepl-design.md](nrepl-design.md) (R0, R9). It considered
these attackers:
- a malicious or confused model;
- a malicious repository;
- another local user;
- a hostile application or server;
- races around restarts and reused ports or pids;
- a second agent session.

It ran its own servers and scripts in a copy, against a scratch state directory. It found no way
past the operating-system identity checks: a call reaches only the granted process, and formwork
interrupts and closes only its own sessions **[tested by the reviewer]**. Each finding below was
then fixed with a regression test **[tested]**.

| # | finding | severity | what was done | test |
|---|---|---|---|---|
| 1 | a hostile server could exceed the bounds: many large strings in one message (600 MB of memory), thousands of values for one form (a 15 MB result), whole exception texts | medium | 1 MiB kept per message, 1,000 replies per request, 100 values per form, 64 statuses, exception texts cut to 3,000 characters | `values-exceptions-and-messages-are-bounded` |
| 2 | formwork's own commands let a shell make up a Pi session with its own key and admit it with `--admit-confirmed`, or put a key on a Claude Code session | medium | keys only on new sessions (or replacing a dead process's), one key per process; the caller must be the key's process; a session keeps its first harness; `attached-eval` refuses unless the user switched the tool on. Documented as safeguards of the interface, not a barrier: a same-user process can still edit formwork's files | `the-command-line-serves-only-the-pi-extension`; from inside Pi, all three ways refused |
| 3 | two first callers could each create the per-process lock file and both hold "the" lock | medium-low | the lock file is created in place, never renamed over | `the-lock-holds-when-two-create-it` |
| 4 | a revocation could be lost to a concurrent change of the store, and did not stop a call in progress | medium-low | the store changes under a lock; revocation removes grants by id; the grant and the admission are read again in the lock and before each form | `a-revocation-stops-the-next-form` |
| 5 | an admission outlived the session's end when the same session id came back | medium-low | the registry keeps the last end; an admission older than it does not count | `admission` |
| 6 | the "may still run" marker failed open when the state directory was not private | low | nothing is sent unless the lock and the marker can be had | `without-a-private-state-directory-nothing-is-sent` |
| 7 | Pi's "yes" could admit a grant other than the one the dialog showed | low | the dialog's grant id is sent back; another grant admits nothing | `admission` |
| 8 | text from the application, the server or reports reached the agent and the attach screen unsanitized | low | control characters removed everywhere; the application's output indented so no line reads like formwork's | `application-text-cannot-pose-as-formworks` |
| — | notes | — | the outcome text no longer understates Babashka's interrupts; `--port` is parsed; the session records are read only from private files and kept when the server does not answer; the design's superseded passages are marked | — |

**What is left, by design.** A process of the same user can get around attached evaluation in
several ways:
- connect to the nREPL port itself;
- edit formwork's files;
- drive a terminal;
- start an agent session of its own in a subshell;
- start formwork's MCP server itself, so that an admitted Claude Code session skips Claude
  Code's per-tool prompt.

[attach.md](attach.md) says so.

**A second review, of the fixes** (the same day, by another reviewer that had not written the
code). It confirmed findings 3, 4 and 7 closed. It showed that three were not fully closed, and
found a regression. Each item below was then fixed with a regression test **[tested]**, and the
reviewer's reproductions were run again against the fixed code:

| item | what the reviewer showed | what was done | test or run |
|---|---|---|---|
| 1, again | the budget counted only kept string bytes: one message of 5,000 lists of 10,000 empty strings took the client to 1.59 GB | every decoded value costs 32 bytes of the 1 MiB budget | `values-exceptions-and-messages-are-bounded`; the reviewer's message is now refused after 66 ms, peak 114 MB (71 MB at start) |
| 2, again | one shell could still register a session of its own with its own key and admit it through `--admit-confirmed`, because the key's process was then the shell; a caller's own `--tools` switched the tool on; a shell could re-key an admitted session whose Pi had died | `attached-eval` serves a Pi process only when its input is a terminal (Linux: /proc; macOS: `lsof` of that one descriptor), which a command an agent runs does not have; the switch is read without the caller's `--tools`; a key replaced after its process has gone counts as the session's end | `the-command-line-serves-only-the-pi-extension`, `reading-a-terminal`; the reviewer's three scripts now refused |
| 5, again | the registry's cleanup forgets an ended session after two hours; noted again, the session got its old admission back | an admission older than the session's registry entry does not count | `a-session-the-registry-noted-again-is-admitted-anew` |
| 8, again | harness names, a grant's project in Pi's dialog, Unicode line separators and bidirectional controls were not cleaned | cleaned | `application-text-cannot-pose-as-formworks` |
| regression | a Pi session first noted without a key could never get one (as when the loop's directory came later) | a key is taken on any new registry entry; it is replaced only at a SessionStart | `the-command-line-serves-only-the-pi-extension` |
| low | `attach --off` failed in a directory that was not private, where the grants were still honoured | the grant store counts only in a private directory, as it is written | `the-grant-store-counts-only-in-a-private-directory` |
| low | `attach --admit` reported success when the store could not be written; the lock's refusal message did not name a directory that was not private | both corrected; also, a session whose admission ended can be admitted again (it was not offered) | `admitting-again-a-session-whose-admission-ended`; `without-a-private-state-directory-nothing-is-sent` |
| read | the registry was written without a lock, so an end could be lost to a concurrent hook | the registry changes under a lock (waited for at most 2 s) | — |
| found while fixing | with the live loop switched off, hooks registered no session, so attached evaluation could identify none | sessions are registered where attached evaluation is switched on, or a grant store exists | `attached-evaluation-registers-sessions-without-the-live-loop` |

Driving a terminal of its own (for example with `script`) still lets a same-user process pass the
terminal check. That is the D2 bar, the same as `formwork attach`'s, and attach.md says so.

**A third, focused review, of the 0.5.0 decisions** (R0c in [nrepl-design.md](nrepl-design.md),
by another reviewer, on the code before the release). It covered:
- the refusal of malformed code, including that reading evaluates nothing;
- harness gating on both paths;
- text injected into Pi's dialog;
- what a repository can control;
- the hooks' check whether to register sessions.

It also reran the earlier reproductions: self-admission, re-keying, the flood of empty values
and the lock race. All of them held. It found no release-blocking defect and three low ones,
each fixed with a regression test **[tested]**:

| item | what the reviewer showed | what was done | test or run |
|---|---|---|---|
| D1 | some later forms pass formwork's reader check and fail in the runtime's reader, so the forms before them ran: `#?@` at the top level, an invalid `#inst`, an unknown alias or tag | refused before anything is sent: top-level `#?@`, and an `#inst` or `#uuid` its reader would not accept. Aliases, other tags and compiling depend on the process and are decided there; attach.md says so | `malformed-code-is-refused-before-anything-is-sent`; against nREPL 1.5.1: `#?@`, `#inst` and `#uuid` refused with no marker written; an alias and an unknown tag fail after the earlier form ran, as documented |
| D2 | a carriage return inside a string was sent as a newline (rewrite-clj's text of a node) | each form is cut out of the code by position, exactly as written. nREPL's reader itself still reads a carriage return in code as a newline, with any client (nREPL 1.8.0 and Babashka's server checked) | `malformed-code-is-refused-before-anything-is-sent` ("each form exactly as written") |
| D3 | 100,000 nested `[` exhausted the reader's stack and ended formwork's MCP server, with every tool (also before 0.5.0, through the managed `clj_eval`) | refused as nested too deeply; the MCP server answers any tool's stack overflow as that tool's failure and goes on | `deep-nesting-does-not-end-the-mcp-server` |
| note | a registry entry first noted without a harness (hook settings older than 0.4.0) takes the harness the next registration names | kept: it gains nothing without the harness's own session identity (Claude Code's session id with its process as an ancestor, or the Pi process's key) | — |
| note | the MCP server offers the tool when its own command line names it, even if the project's `.formwork.edn` leaves it off | kept: the tool list is a choice of visibility, not of authority | — |
