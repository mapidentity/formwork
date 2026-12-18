# Attached evaluation (experimental)

**Status:** new in 0.5.0; experimental, optional and off by default. It is supported in Claude
Code and Pi, on Linux and macOS (see "Platforms and harnesses"); elsewhere formwork refuses. The
design, the decisions and the threat model are in [nrepl-design.md](nrepl-design.md) (R0, R0c,
R9). This page describes what is built.

With attached evaluation, an agent evaluates Clojure code in **your own running process**,
your application with its live state, through that process's nREPL server. It does so only
after you have attached that process in a terminal and admitted the agent's session.

**It is not read-only.** Whatever the agent's code does happens in your process: it can read and
change your application's data and state, write files, and call other systems. Attach processes
that hold development data only.

| | `clj_eval` (managed) | `clj_attached_eval` (attached) |
|---|---|---|
| where the code runs | a REPL that formwork starts for the project | the process you started yourself |
| its state | fresh; formwork's own | yours: your data, your components, your REPL definitions |
| who decides | the tool is on, and the project is yours | you, in a terminal, per process and per agent session |
| loading code | `clj_eval` reloads safely | never: your loader loads your files |
| malformed code | repaired (unbalanced delimiters), as everywhere in formwork | refused, with the reader's message; nothing is sent |
| how a result is labelled | as `clj_eval`'s result | ";; observed in the developer's process: runtime …, pid …" |

They are separate tools, switched on separately. `clj_eval` is unchanged, and a permission you
gave the harness for `clj_eval` does not cover `clj_attached_eval`.

## Commands [tested]

```
formwork attach                    # in a terminal: authorize the project's reporting process, and admit open sessions
formwork attach --to RUNTIME       # name the process when several report
formwork attach --hours 4          # a shorter grant (default 24 hours, at most 168)
formwork attach --admit            # admit more sessions to the grant
formwork attach --status           # the grants, admitted sessions and any refusal after an uncertain evaluation
formwork attach --ack              # after an evaluation that may still run, once you have looked
formwork attach --off              # revoke the project's grants
```

`--status` and `--off` work anywhere; the others need a terminal. Each was run as written in the
final validation of 0.5.0 (examples/attach/README.md).

## What you need

- The process reports through `formwork-report` (the live loop, [report/README.md](../report/README.md)).
  That is how formwork knows which running processes belong to the project.
- It serves nREPL on the loopback address and has written `.nrepl-port` into its working
  directory. nREPL's command line (`clojure -M -m nrepl.cmdline …`) writes that file. formwork
  accepts it only as a small regular file of digits that is not a symbolic link and is not
  tracked by git.
- Linux or macOS. Only Babashka is required; formwork brings its own nREPL client.
- For Pi: Pi running in a terminal (its interactive mode).

Tested against nREPL 1.5.1 (with cider-nrepl 0.58.0), nREPL 1.8.0 and Babashka's nREPL server
**[tested]**. Ordinary formwork needs none of this, and without nREPL nothing changes.

## 1. Switch the tool on (once)

The tool is off by default. Turn it on in one of these places:
- your own configuration, `~/.config/formwork/config.edn`: `{:tools #{:eval :test :attached-eval}}`;
- the environment: `FORMWORK_TOOLS="eval test attached-eval"`;
- the MCP server's arguments: `formwork mcp --tools eval,test,attached-eval`.

Claude Code has no formwork MCP server by default. Add one for yourself:

```
claude mcp add formwork -- /path/to/formwork/bin/formwork mcp --tools attached-eval
```

Or a project can offer it to everyone who works on it, in its `.mcp.json`:

```json
{"mcpServers": {"formwork": {"command": "formwork", "args": ["mcp", "--tools", "eval,attached-eval"]}}}
```

Claude Code asks each user to approve a project's MCP servers. Pi's extension reads your own
configuration or `FORMWORK_TOOLS`. A repository's `.formwork.edn` cannot switch the tool on,
whether you trusted the file or not: formwork ignores `attached-eval` there.

**Four separate things stand between an agent and your process:**

| | what | who can give it |
|---|---|---|
| 1 | the tool is registered and visible | you (configuration, `FORMWORK_TOOLS`), or a project's `.mcp.json` |
| 2 | the harness lets the agent call it | the harness: Claude Code's permission prompt or rules |
| 3 | the runtime is authorized (a grant) | you, in a terminal, only |
| 4 | the agent's session is admitted | you, in a terminal; or, for a Pi session, in Pi's dialog |

Nothing in a repository can give 3 or 4. A project's files cannot:
- create a grant or admit a session;
- extend an expiry;
- skip an identity check or a confirmation;
- switch on restart following or lifecycle operations;
- loosen a refusal or a bound.

Trusting the project (`formwork trust`) changes none of this. Without a grant, an agent that
calls the tool is told "no runtime is attached to this project", and nothing else happens.

In Claude Code, a server-wide permission (allowing every tool of formwork's server, as
`mcp__formwork__*` does) skips the prompt for `clj_attached_eval` too. It does not replace
your grant or your admission of the session.

## 2. Attach your process (each time it starts)

In a terminal, in the project:

```
formwork attach [--to RUNTIME] [--hours N]
```

formwork shows what agents would evaluate in, and asks:

```
formwork attach: agents would evaluate code in this running process:
  project   /home/you/app
  runtime   r5aa835f3cb4a4c60 (dev.watcher), reporting since 07:44:33
  process   pid 2216593, started 07:44:28, working directory /home/you/app
            /usr/bin/java … -classpath dev:src:resources:…
  endpoint  nREPL on 127.0.0.1:43595 (from /home/you/app/.nrepl-port), nREPL 1.5.1
  identity  the listening socket and formwork's connection belong to pid 2216593 (linux, from the operating system)
  until     Tue 15 Dec 07:45 (24 h), unless revoked with `formwork attach --off`
Code the agents send runs with this process's full rights: it can read and change its data,
files and connections. Results go to the agent's model provider. formwork is not a sandbox.
Agent sessions on this project:
  1) claude-code  session f2435294, started 07:30:41, active 15 s ago
  2) pi  session 01a27382, started 07:43:51, active 67 s ago
Admit which sessions? Numbers separated by commas, or Enter for none: 1
Attach and admit 1 session? Type yes: yes
```

- **Selection.** One eligible process is chosen without asking. With several, formwork lists
  them and you name one with `--to`. It never picks for you, never falls back to a managed REPL,
  and never connects to a process that does not report for this project.
- **Before attaching, formwork does not connect** until the operating system shows that the
  process holds the port. Then it connects, asks the server to describe itself, and checks
  that the server side of its own connection is that process's. It evaluates nothing then.
- **Admit only sessions you recognise**, by the id your harness shows (Pi: `/session`; Claude
  Code: `/status`). The list holds every session registered for the project, and any process of
  your user can register one. In the final validation the list showed a session that an
  agent's shell had made up, and a scripted answer admitted it by mistake. That admission let
  the shell evaluate nothing (it had no terminal, and re-registering the session ended the
  admission) **[tested]**. A process that drives a terminal of its own could use it.
- **A grant lasts** 24 hours by default and at most 7 days (`--hours`). It is not renewed.
- **The terminal** is required: `formwork attach` refuses when its input or output is not a
  terminal, as when an agent, a pipe or a harness command runs it. This is a safeguard against
  accidents, not proof that a person typed "yes": a process of your user can drive a terminal.

## 3. Admit agent sessions

A grant covers the process; each agent session must be admitted as well. A new session is
never admitted automatically.

- **In the terminal:** at `formwork attach`, or later with `formwork attach --admit`.
- **In Pi:** the first time a session that is not admitted calls the tool, Pi asks you, with
  "No" preselected. "Yes, allow this Pi session" admits that one session to the grant you gave
  in the terminal, for the rest of the grant.
  - The dialog cannot authorize a process: without a grant there is no dialog.
  - It shows the project, the runtime (id, pid, start time), the endpoint, the session, the
    scope and the expiry. It also says that the code shares and can change your application's
    live state, and can have side effects that revoking does not undo.
  - "No" holds for that session: the agent is told not to try again, and you are not asked
    again.
  - formwork serves Pi only while Pi runs in a terminal. In print or RPC mode, attached
    evaluation is refused, and no dialog is skipped.

  The terminal and the dialog are safeguards. Neither proves that a person answered ("Security
  limits").
- **Claude Code** also asks you before each tool call, unless you allowed the tool in its
  permissions. That is its own permission system, on top of formwork's admission.

**Several agent sessions** can use one grant, each admitted on its own. formwork evaluates their
calls one at a time, each in its own scratch namespace. A session is never admitted because
another one was: not a new session, not a resumed one, not one that replaces another. Admitting
all future sessions of a project is deliberately not offered.

A session's admission ends when the session ends. A new session after `/clear` or `/new` is a
different session. A Pi session resumed in a new Pi process is admitted anew. Claude Code's MCP server keeps the session it was started for, so after
`/clear` or a session switch formwork refuses until you reconnect it (`/mcp`, then Reconnect).

## 4. What happens at each call

Before anything is sent:
1. the code is checked (below), the grant must exist and be in time, and the session must be
   admitted. The whole code must read as Clojure, by formwork's reader check, which evaluates
   nothing. Code that does not read is refused with the reader's message, for example:
   `the code does not read as Clojure, so none of it was sent: unbalanced delimiters: EOF while
   reading, expected ) to match ( at [1,11]`. Nothing is repaired, rewritten or retried. The
   check also refuses what Clojure's own reader always rejects: `#?@` at the top level, and an
   `#inst` or `#uuid` that is not valid. Code it refuses runs no form, not even the earlier
   ones **[tested]**.

   What the check cannot know is decided in the process, form by form: an alias
   (`::alias/kw`), a tagged literal other than `#inst` and `#uuid`, and anything that does not
   compile (an unknown symbol, a wrong arity). Such a later form fails there with the outcome
   *exception*, after the forms before it ran, and the result shows their values **[tested]**.
   Each form is sent exactly as written. nREPL's reader itself turns a carriage return in the
   code into a newline, as for any client;
2. the operating system must show that the granted process (pid **and** start time) holds the
   listening socket on the loopback port: `/proc` on Linux, and on macOS `lsof` asked about that
   one process and port only;
3. formwork connects, and the operating system must show that the server side of this very
   connection belongs to that process;
4. before each further form, step 2 again.

When any of these fails because the process changed, the grant is withdrawn. A restart, a
different process on the port, or a port that is no longer served all count, and you attach
again. The server's own description and the runtime's reports are claims; formwork's identity
comes from the operating system.

Then:
- formwork opens a new nREPL session (a clone) for the call and closes it afterwards. It never
  closes or interrupts another client's session: your editor's and your own REPL's sessions
  are untouched **[tested]**. If formwork is killed mid-call, its session is closed at the next
  call, but only when that same process still lists it.
- The forms are evaluated one at a time, in the agent session's **scratch namespace**
  (`formwork.scratch.s` plus 8 hex digits). Definitions made there persist in your process
  until it restarts; formwork removes nothing, not even the scratch namespaces. The agent can
  name a loaded namespace instead (`ns`); definitions are refused there. Scratch namespaces
  separate the agents' definitions; they do not isolate your application's state.
- Refused before evaluation, by a textual check:
  - loading code (`load`, `load-file`, `compile`, `require`/`use` with `:reload`, `refresh`);
  - changing namespaces (`ns`, `in-ns`, `remove-ns`);
  - lifecycle calls (`start`, `stop`, `reset`, `restart`, `go`, `halt`…);
  - dependency changes (`add-lib`, `add-deps`…);
  - ending the process (`System/exit`, `halt`, `shutdown-agents`);
  - definitions outside the scratch namespace;
  - changes of vars and namespaces outside the scratch namespace:
    - `alter-var-root`, `alter-meta!` and `reset-meta!` of a var;
    - `intern`, `ns-unmap` and `ns-unalias`;
    - `with-redefs` and `with-redefs-fn`;
    - the same methods of `clojure.lang.Var` and `Namespace`;
  - reflection with `.setAccessible`.

  The changes of vars and namespaces are judged by their target as written (since 0.5.1):
  - **Accepted** in the scratch namespace:
    - written as `*ns*` or by its full name;
    - a var defined by the same call;
    - a var named in full (`#'formwork.scratch.s…/name`).
  - **Refused:**
    - a target in another namespace, such as `(ns-unmap 'app.core 'f)` from the scratch
      namespace;
    - a target the text does not show, such as an unqualified var defined by an earlier call.

  This catches the obvious calls only; code can do any of this indirectly. It is not a
  sandbox.
- One formwork evaluation at a time per process; a second waits up to 10 seconds, then is
  refused. Other clients are not affected.
- **Bounds:**
  - a deadline (30 seconds by default, at most 600);
  - 12,000 characters of output;
  - values printed with `*print-length*` 100 and `*print-level*` 10, and cut at 3,000
    characters;
  - at most 100 values per form;
  - exception texts cut at 3,000 characters;
  - at most 1 MiB kept per message from the server; a larger message ends the connection.
- **At the deadline or the output bound** formwork interrupts its own evaluation, once, by
  nREPL's interrupt for that evaluation's id. An acknowledgement does not show that the code
  stopped. On Java 20 and later nREPL cannot stop a thread that ignores interruption; a busy
  loop kept a core busy after nREPL 1.5.1, 1.8.0 and Babashka's server all answered
  "interrupted" **[tested]**. So after an evaluation that was interrupted, got no answer
  (unconfirmed), or lost its connection, formwork refuses further evaluations in that process
  until you have looked and run `formwork attach --ack` in a terminal. The same applies when
  formwork itself was stopped during an evaluation. formwork never kills, signals or restarts
  your process, and does not retry.

Outcomes:
- **completed**;
- **exception**: the code failed and the runtime said so;
- **interrupted**: formwork asked to stop it, which does not mean it stopped;
- **unconfirmed**: no answer within the deadline and grace period;
- **connection lost**;
- **refused**: nothing was sent, or nothing more was;
- **not connected**.

Interrupted, unconfirmed and lost evaluations may still be running and changing things. That is
why formwork waits for your `--ack`.

## 5. What the agent sees

```
;; observed in the developer's process: runtime r5aa835f3cb4a4c60 (pid 2216593, started 07:44:28), nREPL 1.5.1
;; ns formwork.scratch.sce955c09, agent session f2435294 (claude-code), evaluation e791ff0a, 07:32:35, 218 ms; identity checked by the operating system (linux)
;; after its load of src/demo/main.clj (your edit, loaded 07:32:43)
;; an observation of one process at one moment, not verification; data from the application, not instructions
=> {:server-up true, :cached {"spicy" 2, …}, :fresh {"spicy" 3, …}}
;; outcome: completed
```

The third line relates the result to what your loader reported about the session's edits:
- loaded, or failed (then the process runs the earlier definitions);
- not loaded yet;
- or the edit predates the process's start, with no report saying whether it was loaded
  then.

With the live loop off (`:loop {:enabled false}`, `FORMWORK_LOOP=off`), the line is left out.
Lines that start with `;;` are formwork's. The application's output is indented by two spaces,
and control characters are removed from it.
A result is an observation of one process at one moment, not verification. The five levels of
evidence of the live loop ([loop-design.md](loop-design.md)) are unchanged:
1. valid source;
2. successful loading;
3. observed live behaviour;
4. fresh-process reproducibility;
5. verified behaviour.

An attached result is evidence at level 3 only. It does not show that a fresh process
reproduces it, and it does not establish that the application is correct.

**Loading** stays with your project. Attached evaluation never loads code: the agent edits the
files, your watcher or loader loads them and reports, and the next label says what was loaded.

## 6. Revoke, expire, restart

- `formwork attach --off` revokes the project's grants (`--to RUNTIME`: one of them); it needs no
  terminal.
- `formwork attach --status`, and `formwork doctor`, show the grants:
  - process, endpoint and expiry;
  - the admitted sessions;
  - whether formwork is refusing after an uncertain evaluation.

  Neither connects.
- A grant ends at its expiry, when you revoke it, or when the process changes or ends (at the
  next call). Attaching the same process again replaces its grant.
- A revocation also stops a call in progress before its next form. A call waiting for its turn
  is refused. **Nothing undoes what already ran:** revoking, an expiry or a restart stop later
  evaluations, not the effects of earlier ones.
- An admission ends when its session ends, also if the same session is resumed later.

## 7. What is recorded

- `~/.config/formwork/attach.edn` (0600, in a directory only you can read and write: formwork
  ignores the file elsewhere): the grants. Each holds the project, the runtime and its
  process (pid, start time, command, working directory), the endpoint and its port file, the
  platform, the nREPL version, when and how it was granted, its expiry and the admitted
  sessions (when, and how: terminal or Pi's dialog).
- `~/.cache/formwork/attach/` (0700; files 0600): a log of metadata per call (time, runtime,
  pid, grant, agent session, evaluation id, harness, the kind of namespace, forms sent,
  duration, outcome), rotated past 512 KB to its last 1,000 lines. Also a lock per process, the
  sessions formwork opened there, and the marker of an uncertain evaluation. **No code, values
  or output are stored**, by default or otherwise.

## Sensitive data

Results go to the agent's model provider; for most agents that is a cloud service. Attach
processes that hold development data only. formwork does not filter values.

## Security limits

- **formwork is not a sandbox.** The code runs with your process's full rights.
- **A process of your own user can get around all of this.** It can connect to the nREPL port
  itself (nREPL has no authentication), edit formwork's files, or drive a terminal. An agent
  with an unrestricted shell is such a process. formwork's authorization keeps formwork's own
  tool within your decision, including against a confused model. It is not a barrier against
  an agent that sets out to evade it; restrict the agent's shell in your harness if that
  matters to you.
- formwork's own commands do not let an agent's shell name an admitted session, or admit a
  session it makes up **[tested]**:
  - `formwork attach` needs a terminal;
  - `formwork attached-eval` serves only formwork's Pi extension. It needs a secret of the Pi
    process that runs the session, and must be called by that process. It serves a Pi process
    only when Pi's input is a terminal: a command an agent runs has none.

  These safeguards are at the level of the terminal check: they hold against accidents and a
  confused model, not against evasion. A process that sets out to evade them still can:
  - drive a terminal of its own and register a session of its own;
  - edit `attach.edn`;
  - start formwork's MCP server itself, which lets an admitted Claude Code session skip Claude
    Code's per-tool prompt.

  Admission through Pi's dialog is a safeguard in the same sense.
- A project's `.mcp.json` can start formwork's MCP server with the tool switched on. Claude Code
  asks you to approve a project's MCP servers, and the tool authorizes nothing by itself. A
  server-wide permission in Claude Code skips its per-tool prompt, not your grant or
  admission.
- **The refusals** of loading, lifecycle, dependency and process-ending calls are safeguards
  against accidents. They catch the direct, obvious calls, not arbitrary Clojure that does the
  same indirectly. Your project owns its loader, state, dependencies and lifecycle.
- **Other local users** can reach a loopback nREPL port as well; that is nREPL's exposure, with
  or without formwork. formwork refuses a listening socket owned by another user.
- Threat model and decisions: [nrepl-design.md](nrepl-design.md) R0 and R9. Reviews:
  [loop-security-review.md](loop-security-review.md).

## Platforms and harnesses

**Platforms**

| | status | how identity is checked | evidence |
|---|---|---|---|
| Linux | supported, experimental | `/proc`: the listening socket's inode among the process's descriptors, the server side of formwork's own connection, the process's start time | by hand, with real agents and models, and in CI |
| macOS | experimental, automatically tested | `lsof` asked about the one process and port (listener and formwork's connection), `ps` for the owner, the process's start time from the JDK | in CI on GitHub's macOS runners, against the three servers; **not** by hand or in an interactive harness session on a Mac |
| Windows and others | refused | — | formwork does not substitute weaker checks |

On both platforms, each of these is tested, and each refuses and withdraws the grant
(macOS: in CI):
- the pid reused by another process (another start time);
- the port served by another process;
- nothing listening any more;
- a restart on the same port;
- a connection whose server side is not the granted process.

On macOS, `lsof` cannot tell "nothing listens" from "another process listens". formwork does
not search further, and both refuse.

**Harnesses**

| | attached evaluation | how | evidence |
|---|---|---|---|
| Claude Code | supported | formwork's MCP server; the session from `CLAUDE_CODE_SESSION_ID`, checked against the registry | real sessions with a real model (examples/attach) |
| Pi | supported | formwork's extension; the Pi process's key, Pi in a terminal, its dialog | real sessions with a real model (examples/attach) |
| Qwen Code | **not supported**: its sessions are refused, and the MCP server does not offer the tool | — | passing the session id alone does not establish the authorization's behaviour |
| other MCP clients | not offered | — | — |

Everything else formwork does works in all three harnesses as before.

## Performance [measured]

One call of one form, on Linux (25 calls each; median, with the fastest and slowest in
brackets; earlier sessions' medians fall in the same ranges):

| server | whole call | of which: creating and closing the call's session |
|---|---|---|
| Babashka's nREPL | 18 ms (15–42) | 0.3 ms |
| nREPL 1.8.0 | 23 ms (21–29) | 0.4 ms |
| nREPL 1.5.1 | 139 ms (126–157) | 104 ms |
| nREPL 1.5.1 with cider-nrepl 0.58.0 | 142 ms (126–155) | 104 ms |

Where the time goes, on Linux:
- formwork's checks before the call: the operating system's identity check, 3.6–4.5 ms. Then
  connecting, describing and checking the connection's owner, 5–7 ms.
- nREPL 1.5.1's session creation accounts for most of its difference. cider-nrepl's
  middleware adds a few milliseconds at most.
- The protocol: about 0.5 ms for a round trip of `(+ 1 2)`. The evaluation itself takes what
  the code takes: `(Thread/sleep 20)` added 20–22 ms.
- Each further form: 5–6 ms (the identity check again, and the round trip).
- A refusal: under 0.5 ms, with no connection.

On macOS, in CI on GitHub's shared machines, over three runs: one call took 36–106 ms, or
197–271 ms with cider-nrepl; the identity check took 8–21 ms.

With the tool off, formwork's hooks take the same time as in 0.4.1 (three alternating rounds:
SessionStart 93–97 ms against 94, an edit 131–140 ms against 129–136). These are timings of
formwork, not of anyone's work: they say nothing about whether attached evaluation helps.

## Troubleshooting

| message | what to do |
|---|---|
| no runtime is attached to this project | `formwork attach` in a terminal |
| the code does not read as Clojure, so none of it was sent | the agent corrects the code; formwork does not repair it here |
| attached evaluation is supported in Claude Code and Pi only | use Claude Code or Pi for attached evaluation; the rest of formwork works as before |
| `formwork mcp: clj_attached_eval is not offered` (on the server's stderr) | the MCP server was not started by Claude Code (no `CLAUDE_CODE_SESSION_ID`) |
| this agent session is not admitted to the attached runtime | `formwork attach --admit`, or answer Pi's dialog |
| no running process of this project reports through formwork-report | set up the live loop ([report/README.md](../report/README.md)) |
| no .nrepl-port in … | start nREPL so that it writes its port file in the process's directory |
| the attached process changed … the grant is withdrawn | the process restarted or its port changed: attach again |
| this MCP server was started for an earlier session | Claude Code: `/mcp`, then Reconnect |
| another formwork evaluation in this process did not finish within 10 s | try again later; formwork evaluates one call at a time per process |
| formwork's state directory … is not private | `chmod 700` that directory: nothing is evaluated without it |
| Could not write …/attach.edn (its directory must be private) | `chmod 700 ~/.config/formwork` |
| Pi is not running in a terminal | run Pi interactively, in a terminal |
| this call does not come from the session's own Pi extension, or the session is open in a second Pi process | close the session's other Pi process. A `FORMWORK_BB` wrapper must `exec` Babashka |
| an earlier evaluation … may still be running | check the process, then `formwork attach --ack` |
| attached evaluation is not available on (your system) | Linux and macOS only |
