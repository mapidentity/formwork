# Security

formwork runs inside an agent harness, on code the agent is changing, often in a repository
someone else wrote. This file says what formwork executes, when, and on whose authority, so that
you can decide what to switch on.

## Reporting a vulnerability

Please report it privately through GitHub's security advisories for
[mapidentity/formwork](https://github.com/mapidentity/formwork/security/advisories/new), not in a
public issue.

## What runs, and when

| capability | default | runs project-controlled code? | on whose authority |
|---|---|---|---|
| delimiter repair, nesting note | on | no: formwork's own reader and lexer | — |
| diagnostics | on | clj-kondo runs the project's `.clj-kondo` hooks, in clj-kondo's interpreter: no file, process or environment access (checked with clj-kondo 2026.12.07) | the same as any editor with clj-kondo or clojure-lsp |
| formatting (`formwork format`, `:format {:auto …}`) and the formatter's layout for nesting notes | off (nesting notes: on) | no, unless you allow it: the installation is formwork's own cljfmt or zprint library, a version the project declares (loaded inside formwork only after your `formwork setup`, see below), or the formatter's program (on your `PATH`, or named with `:format {:executable …}`), run in a private directory. The configuration is read as data: `.cljfmt.clj` with `#=` evaluation off and passed to a program only as formwork's copy; zprint options with a list or symbol are refused, as the program's command line would evaluate them | you, or the project's `.formwork.edn` (formatting only rewrites layout, and checks that it did); a program named there: **you**, with `formwork trust` or a trusted folder |
| `formwork format --project-command` | on request | **yes**: the project's own formatting command | you, each time |
| automatic verification (`:verify {:auto …}`) | off | **yes**: the project's test command, from hooks, without a prompt from the harness | **you**: an option, `FORMWORK_VERIFY`, your user configuration, or `formwork trust` for the project's `.formwork.edn` (that file's content; a change needs trusting again), or a folder you trust (`:trust` in your user configuration, `FORMWORK_TRUST`: every `.formwork.edn` in it, at any content) |
| `formwork verify`, `formwork test`, `clj_test` | on request | **yes**: the project's test command or test runner | the caller: you, or the agent through a tool the harness lets it use |
| `formwork eval`, `clj_eval` (REPL) | off | **yes**: any code, in a long-lived project process | opt-in tool (`:tools`); then the agent |
| `formwork snapshot --deps`, REPL start | on request | **yes** for Leiningen (`project.clj` is a program) and for dependency resolution (`clojure -Spath`, `bb`), which may download | the caller |
| `formwork guard on` | on request | no; adds one dependency to your `~/.clojure/deps.edn` (its guard files live in `~/.local/share/formwork`), so your own JVM test runs get the deadline and short reports; `formwork guard off` removes it | you |
| `formwork setup` | on request | no; downloads clj-kondo (Babashka's pod registry, GitHub) and the formatter library (Clojars, Maven Central). For a version the project declares, it records the jar it loaded, and formwork loads that version only while the same jar is there | you |
| reading the project's load reports and pointers (the live loop; experimental, since 0.4.0) | on, but inert until a process of the project reports through `formwork-report` | no: formwork reads files the project's process wrote and runs nothing there | you, by adding `formwork-report` to your development alias; off with `FORMWORK_LOOP=off` |

Discovering a project's commands (bb tasks, `deps.edn` aliases, `Makefile` targets,
`package.json` scripts) only *reads* files. A discovered command runs only for its purpose
(`test`, `fmt`) and only when one of the authorities above asks for it. formwork never runs
commands found in documentation.

## The harness's permissions

Hooks and extensions run outside the harness's per-tool permission prompts. That is why nothing
that executes project code runs from a hook unless you switched it on (or trusted the project's
request): a cloned repository cannot make your agent's hooks run its commands. A repository
cannot trust itself either: formwork reads `:trust` only from your own configuration and
`FORMWORK_TRUST`. A folder you trust there is the exception you choose: a repository you clone
into it is trusted as if you had run `formwork trust` in it, and stays trusted when its
`.formwork.edn` changes. `FORMWORK_TRUST`, like `FORMWORK_VERIFY` and every other `FORMWORK_*`
variable, counts as yours wherever it is set, including by a harness that lets a project set
environment variables for its hooks. When the agent
itself calls `formwork verify` or `formwork test` through its shell tool, the harness's own
permission rules apply as for any other command. The Claude Code commands `/formwork:trust` and
`/formwork:setup` can only be started by you; the model cannot invoke them.

## Boundaries

- formwork's own tools that take a path from the model (`clj_outline`, `clj_replace_form`,
  `clj_insert_form`, `formwork format FILE`) act only inside the repository (or project) they
  run in.
- The automatic checks follow no symbolic link out of the project and leave nested repositories
  (submodules, vendored checkouts) alone. A file the agent edited through a link is repaired
  where the link points, as the agent's own edit was.
- A repair or formatted form is written only if the file still holds the text that was checked.

## The live loop's reports (experimental)

A process of the project that uses `formwork-report` writes what it loaded and what the
developer pointed at into `~/.cache/formwork/loop/`. The design is in
[docs/loop-design.md](docs/loop-design.md) §8; in short:
- **Who can write reports:** any process of your user, as any of them can write your files. The
  directory is 0700 and the files 0600; formwork ignores files and directories that another user
  owns, that others may write to, or that are symbolic links. These permissions keep other users
  out; they say nothing about whether a report is true. formwork treats every report as an
  untrusted observation, and the mechanism is not a sandbox.
- **Scope:** a report reaches a session only when the reporting process's directory and the
  session's root are the same or nested; an address outside the session's repository is
  dropped; a pointer goes to one session, once.
- **Reports authorize nothing.** They never run code, change a setting or extend a permission.
  The one effect on the agent is that a failed load of its own text keeps it working once at
  Stop, and only when the failure is attributable: the text the agent's edit tool wrote, a
  running process known to be the one that reported (process id and start time), and a complete
  history. Changes found after a shell command, uncertain processes and unknown load statuses
  never block.
- **Reliability:** a malformed or oversized report is skipped and never stops formwork's other
  work; reports of a process that has ended, or of an earlier text, are never taken as evidence
  about the current one; the files kept are bounded (512 KB per process, deleted seven days
  after it ended).
- **Fabricated or hostile content:** text from a report reaches the model quoted, cut to a
  bound and introduced as data, not instructions. A repository's code that you run can write
  misleading reports, as it can do anything else as you; it cannot do so through its files.
- **Sensitive values:** the library collects nothing on its own: no environment, request data,
  `ex-data` or arguments; errors carry class, message and position. A value reaches the agent
  only when you share it with `show!`, and from there whatever model the agent uses: a cloud
  provider's, unless it runs locally. Share development data only.
- The review of 2026-12-13 and the release review: [docs/loop-security-review.md](docs/loop-security-review.md).

## Attached evaluation (experimental, since 0.5.0)

`clj_attached_eval` runs an agent's code in a process the developer started, through its nREPL
([docs/attach.md](docs/attach.md); threat model in [docs/nrepl-design.md](docs/nrepl-design.md)
R9). In short:
- **Nothing in a repository authorizes it.** Configuration, trust, port files, reports and
  tool calls do not count. A project's `.mcp.json` may register the tool, which only makes it
  visible; its `.formwork.edn` cannot switch it on.
  - The developer authorizes a process in a terminal, for at most seven days, without renewal.
  - The developer admits each agent session there. A Pi session can also be admitted in Pi's
    dialog (it defaults to No), but only to a grant the developer already gave.
  - Sessions are never admitted because another one was.
  - A server-wide MCP permission in Claude Code skips the harness's per-tool prompt, not
    formwork's grant or admission.
- **Supported harnesses:** Claude Code and Pi; other harnesses' sessions are refused.
- **The code is read before anything is sent:** malformed code is refused, never repaired, so
  what runs is what the agent wrote. The reading evaluates nothing (`#=` included). What
  depends on the process (aliases, other tagged literals, compiling) is decided there, form by
  form: such a later form fails after the earlier ones ran.
- **Identity comes from the operating system**, before every call: the granted process (pid
  and start time) must hold the loopback listening socket and the server side of formwork's
  connection. A change withdraws the grant. Linux, and macOS (tested automatically in CI, not in
  interactive sessions on a Mac); other systems are refused.
- **formwork is not a sandbox.** The code has the process's full rights. Two kinds of refusal
  are textual checks:
  - obvious loading, lifecycle and exit calls;
  - changes of vars and namespaces outside the agent's scratch namespace, judged by their
    target as written (since 0.5.1). A process of the same user, an agent's
  unrestricted shell included, can connect to the nREPL port itself, edit formwork's files or
  drive a terminal of its own. The terminal check and Pi's dialog are safeguards against
  accidents and a confused model. They are not proof of a person, and not a barrier against
  deliberate evasion.
- **Not read-only, and nothing is undone:** revoking stops later evaluations, not the effects of
  earlier ones. An interrupted or timed-out evaluation may still be running. formwork never
  ends, signals or restarts the developer's process.
- **What leaves the machine:** results go to the agent's model provider. formwork's log holds
  metadata only (no code, values or output), 0600.

## Environment and credentials

Commands formwork starts (tests, the REPL, formatting commands) inherit the harness's
environment, as they would in your terminal: API keys and tokens in that environment are
visible to the project's tests. Start the harness with a reduced environment if that matters.
formwork itself sends nothing anywhere; the only network access is `formwork setup`. Its state
(file snapshots, caches) is kept under `~/.cache/formwork`, readable only by you.

## Supply chain

formwork has no dependencies of its own beyond Babashka: everything else it uses is built into
Babashka. `formwork setup` fetches pinned versions (clj-kondo 2026.12.07 through Babashka's pod
registry, over HTTPS; cljfmt 0.13.1 or zprint 1.3.0 from Clojars, with the repositories'
checksums). A formatter version the project declares is the project's choice: `formwork setup`
fetches it the same way when it is missing. If it is already in your local Maven repository,
that copy is used, and the project's own dependency resolution (with its own repositories) may
have put it there. formwork loads it only after you run `formwork setup` in a project that
declares it, and only while the jar is the one setup recorded (SHA-256). A formatter program on
your `PATH` is yours: a tool such as direnv that adds a project's directory to the `PATH` makes
it the project's. The Pi extension uses only Node's standard library and what Pi itself provides. The
repository and its whole history were scanned for credentials before release 0.2.0.
