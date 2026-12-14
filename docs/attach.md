# Attached evaluation (experimental)

**Status:** experimental and off by default. It is on the `nrepl-attach` branch for 0.5.0, which
is not released. It works on Linux and macOS; elsewhere formwork refuses. The design, the
decisions D1–D18 and the threat model are in [nrepl-design.md](nrepl-design.md) (R0, R9). This
page describes what is built.

With attached evaluation, an agent evaluates Clojure code in **your own running process**,
your application with its live state, through that process's nREPL server. It does so only
after you have attached that process in a terminal and admitted the agent's session.

| | `clj_eval` (managed) | `clj_attached_eval` (attached) |
|---|---|---|
| where the code runs | a REPL that formwork starts for the project | the process you started yourself |
| its state | fresh; formwork's own | yours: your data, your components, your REPL definitions |
| who decides | the tool is on, and the project is yours | you, in a terminal, per process and per agent session |
| loading code | `clj_eval` reloads safely | never: your loader loads your files |

`clj_eval` is unchanged, and a permission you gave the harness for `clj_eval` does not cover
`clj_attached_eval`.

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

Claude Code has no formwork MCP server by default; add one with
`claude mcp add formwork -- /path/to/formwork/bin/formwork mcp --tools attached-eval`
(plus the other tools you want). Pi's extension reads your configuration or
`FORMWORK_TOOLS`.

A repository's `.formwork.edn` cannot switch it on; formwork ignores `attached-eval` there.
Switching the tool on authorizes nothing: an agent that calls the tool without a grant is told
"no runtime is attached to this project" and nothing else happens.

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
- **A grant lasts** 24 hours by default and at most 7 days (`--hours`). It is not renewed.
- **The terminal** is required: `formwork attach` refuses when its input or output is not a
  terminal, as when an agent, a pipe or a harness command runs it. This is a safeguard against
  accidents, not proof that a person typed "yes": a process of your user can drive a terminal.

## 3. Admit agent sessions

A grant covers the process; each agent session must be admitted as well. A new session is
never admitted automatically.

- **In the terminal:** at `formwork attach`, or later with `formwork attach --admit`.
- **In Pi:** the first time a session that is not admitted calls the tool, Pi asks you, with
  "No" preselected. "Yes, allow this Pi session" admits that session for the rest of the grant.
  "No" holds for that session: the agent is told not to try again and you are not asked again.
  formwork serves Pi only while Pi runs in a terminal: in print or RPC mode, attached
  evaluation is refused.
- **Claude Code** also asks you before each tool call, unless you allowed the tool in its
  permissions. That is its own permission system, on top of formwork's admission.

A session's admission ends when the session ends. A new session after `/clear` or `/new` is a
different session. A Pi session resumed in a new Pi process is admitted anew. Claude Code's MCP server keeps the session it was started for, so after
`/clear` or a session switch formwork refuses until you reconnect it (`/mcp`, then Reconnect).

## 4. What happens at each call

Before anything is sent:
1. the code is checked (below), the grant must exist and be in time, and the session must be
   admitted;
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
- Refused before evaluation, by a textual check: loading code (`load`, `load-file`, `compile`,
  `require`/`use` with `:reload`, `refresh`), changing namespaces (`ns`, `in-ns`, `remove-ns`),
  `alter-var-root` and `intern`, lifecycle calls (`start`, `stop`, `reset`, `restart`, `go`,
  `halt`…), dependency changes (`add-lib`, `add-deps`…), ending the process (`System/exit`,
  `halt`, `shutdown-agents`), and definitions outside the scratch namespace. This catches the
  obvious calls only; code can do any of this indirectly. It is not a sandbox.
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

Outcomes: **completed**, **exception**, **interrupted**, **unconfirmed**, **connection lost**,
**refused**, **not connected**.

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
A result is an observation of one process at one moment, not verification. The five evidence
levels of the live loop ([loop-design.md](loop-design.md)) are unchanged; an attached
observation is not a fresh-process check.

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
  is refused.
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
  asks you to approve a project's MCP servers, and the tool authorizes nothing by itself.
- **Other local users** can reach a loopback nREPL port as well; that is nREPL's exposure, with
  or without formwork. formwork refuses a listening socket owned by another user.
- Threat model and decisions: [nrepl-design.md](nrepl-design.md) R0 and R9. Reviews:
  [loop-security-review.md](loop-security-review.md).

## Platforms

- **Linux:** tested by hand and in CI, against the three servers above.
- **macOS:** tested in CI (GitHub's macOS runners) against the same three servers, not by hand.
  It uses `lsof` for the one process and port. That cannot tell "nothing listens" from "another
  process listens", and formwork does not search further; both refuse.
- **Windows and others:** refused. formwork does not substitute weaker checks.

## Performance [measured]

Medians:
- one call of one form, on Linux:
  - 16–20 ms against Babashka's server;
  - 26 ms on nREPL 1.8.0;
  - 132 ms on nREPL 1.5.1 with cider-nrepl;
- the same call on macOS in CI: 36–106 ms, or 197–271 ms with cider-nrepl, over three runs on
  GitHub's shared machines;
- each extra form: about 8 ms;
- the identity check: 2–4 ms on Linux, 8–21 ms on macOS in CI.

With the tool off, formwork's hooks take the same time as in 0.4.1.

## Troubleshooting

| message | what to do |
|---|---|
| no runtime is attached to this project | `formwork attach` in a terminal |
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
