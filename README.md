# formwork

Formwork is a lightweight, model- and harness-agnostic tooling layer that provides AI coding
agents with automatic Clojure syntax repair, project-aware diagnostics, and bounded execution.

> *Formwork*: the temporary mould that holds concrete in shape while it sets. Here: the tooling
> that holds forms in shape while a model writes them.

**Where it is going**: formwork brings AI coding agents into Clojure's live development loop,
connecting developer intent, source code, runtime state and verifiable feedback. 0.4.0 takes
the first, experimental step ([the live loop](#the-live-loop-experimental)); everything else
in this README works without it.

**An early public release.** It is tested on Linux, and its tests pass on macOS. Its interfaces,
configuration keys and optional capabilities may still change before 1.0
([changelog](CHANGELOG.md)). MIT licensed.

## Why

After every change, an agent's next questions are predictable: *does it still read? what did I
break?* Answering them costs a model turns. In Clojure, much of that goes into one mechanical
problem: unbalanced delimiters after an edit.

formwork answers at once, without a model, in the result of the edit or shell command that made
the change. The agent does not learn a new tool or spend a turn asking:

```
Successfully replaced text in src/rules/engine.clj.

Unbalanced delimiters were fixed automatically to match the indentation — line 206: added `)`. That line now reads:
206|             (lookup facts path))))

clj-kondo found 1 new problem in src/rules/engine.clj:
  212:5 error: Unresolved symbol: lookup-path
```

**What the research behind it showed, and what it did not.** In controlled experiments with a
local model, these automatic checks cut the turns spent repairing unreadable Clojure files by
two thirds to four fifths. The reduction was found again on tasks held out until the end.
Delimiter repair was never wrong on 2,649 synthetic errors.

The same experiments did **not** show more tasks solved, and the savings in total turns, tokens
and time seen during development were not confirmed on the held-out tasks. formwork's case is
mechanical reliability and immediate, deterministic feedback, not a general boost to agent
performance. The summary is in [docs/research.md](docs/research.md); the full study is in
[formwork-research](https://github.com/mapidentity/formwork-research).

## Install

You need **[Babashka](https://babashka.org)** (tested with 1.13.231; older versions from
1.12.200 are accepted but untested). Nothing else: no Java, no Node.js, no build step.

### Pi

```sh
pi install git:github.com/mapidentity/formwork            # for you
pi install -l git:github.com/mapidentity/formwork         # for this project only (.pi/settings.json)
pi install git:github.com/mapidentity/formwork@v0.9.0     # pinned to a release
```

| | |
|---|---|
| update | `pi update --extensions` (a pinned install stays at its tag; a project install needs `--approve`, or Pi leaves it out) |
| move a pin | `pi install git:github.com/mapidentity/formwork@v0.9.0` replaces the pinned entry |
| uninstall | `pi remove git:github.com/mapidentity/formwork` (`-l` for a project install: Pi asks you to trust the project, or pass `--approve`) |
| try without installing | `git clone https://github.com/mapidentity/formwork` and `pi -e formwork/adapters/pi/formwork.ts` |
| commands | `/formwork` (doctor), `/formwork setup`, `/formwork trust`, `/formwork config`, `/formwork version` |

### Claude Code

```sh
claude plugin marketplace add mapidentity/formwork
claude plugin install formwork@formwork                   # --scope project: for this project only
```

Inside Claude Code: `/plugin marketplace add mapidentity/formwork`, then
`/plugin install formwork@formwork`.

| | |
|---|---|
| update | `claude plugin marketplace update formwork`, then `claude plugin update formwork@formwork`. Updates arrive with each release (a new version number) |
| pin | `claude plugin marketplace add mapidentity/formwork#v0.9.0` |
| move a pin | `claude plugin marketplace remove formwork` (this uninstalls the plugin), then `claude plugin marketplace add mapidentity/formwork#v0.9.0` and `claude plugin install formwork@formwork`. Adding the marketplace at another tag while it is there is refused |
| uninstall | `claude plugin uninstall formwork@formwork`, then `claude plugin marketplace remove formwork` |
| commands | `/formwork:doctor`, `/formwork:setup`, `/formwork:trust`. While the plugin is enabled, `formwork` is also a command in the agent's shell, unless another `formwork` comes first on your `PATH` (`doctor` tells you) |

### Command line and other harnesses

```sh
git clone https://github.com/mapidentity/formwork
ln -s "$PWD/formwork/bin/formwork" ~/.local/bin/formwork
```

Update with `git pull`, pin with `git checkout v0.9.0`, and uninstall by removing the link and
the clone. For Qwen Code, Codex CLI and other hook-based harnesses, MCP, or any other harness,
see [docs/configuration.md](docs/configuration.md#command-line).

### Then

```sh
formwork setup     # fetch clj-kondo (and the project's formatter) if missing: the only download
formwork doctor    # in a project: what formwork found and what it will do
```

Pi users run `/formwork setup` and `/formwork`; Claude Code users `/formwork:setup` and
`/formwork:doctor`.

Upgrading from an installation made before 0.2.0? See [docs/migration.md](docs/migration.md).

## What it does automatically

| | default | what the agent sees |
|---|---|---|
| **Delimiter repair** | on | when a changed file does not read: closing delimiters re-derived from the indentation, every changed line shown. Repair happens only at line ends, only in forms that do not read, only when unambiguous, and never so that lines the change did not touch end up inside a form the change wrote complete. Otherwise the reader's message with its position, and for a missing string quote, where it most likely is |
| **Nesting note** | on | the file reads, but indentation and delimiters disagree: which line, which form. Not where the project's formatter lays the code out that way |
| **Diagnostics** | on | the clj-kondo findings *this change introduced*, as the project's configuration reports them: what will not compile or run, and what is very likely a bug. Also in the *other* files that use what it changed: callers with the old number of arguments or the old name. No style findings, nothing that was there before |
| **Bounded execution** | on | test runs and evaluations end at a deadline, values print with limits, and reports are condensed. A JVM test run that stalls is stopped, with what each thread waits for |

Everything happens in the background of the agent's own tool calls: after its edits, after its
shell commands and other tools that may change files, and when it wants to stop while a file it
changed does not read (it is told, and continues once).

Where: in a Clojure project (`deps.edn`, `bb.edn`, `project.clj` or `shadow-cljs.edn` here or
above), and at the root of a monorepo with Clojure projects below it, each checked with its own
configuration. Anywhere else formwork only checks a Clojure file the agent edits, and does
nothing else: no other output, no tools.

When something keeps formwork from working in a project, it tells **you** (not the model) once
at the start of a session. Examples: no clj-kondo, or a `.formwork.edn` waiting for your trust.

## Your project's conventions come first

formwork adapts to the project; the project does not adapt to formwork:
- **Linting**: clj-kondo with the project's `.clj-kondo/` configuration.
- **Formatting**: the project's formatter (cljfmt or zprint) with its settings, falling back to
  cljfmt's standard settings. It uses the version the project declares, or the formatter's
  program on the `PATH`, before its own
  ([which installation](docs/configuration.md#which-installation)).
- **Tests**: the project's own test command (a `bb.edn` task, a `Makefile` target, a
  `deps.edn` alias, `lein test`, an npm script).
- **Runtime**: Babashka, the Clojure CLI or Leiningen, as the project uses them.

formwork writes nothing into the project, installs no dependencies, and never runs commands
found in documentation.

**Babashka projects** need nothing beyond Babashka. **JVM projects** need a JDK and the Clojure
CLI (or Leiningen) only to run their tests and REPL. Without them, repair, diagnostics and
formatting still work. Babashka is never used in place of the JVM.

### How it relates to the tools you already use

formwork integrates established tooling. It does not replace any of it.

- **[clj-kondo](https://github.com/clj-kondo/clj-kondo)** finds the problems. formwork decides
  when to run it, and passes on only the new, likely-broken findings.
- **[cljfmt](https://github.com/weavejester/cljfmt)** and
  **[zprint](https://github.com/kkinnear/zprint)** format. formwork runs the project's choice,
  only on the forms the agent changed, and only when asked.
- **[clojure-mcp](https://github.com/bhauman/clojure-mcp)** gives an agent a REPL and
  Clojure-aware editing tools to *choose* from. formwork adds no tools by default: its feedback
  arrives in the results of the tools the agent already uses. The two can be installed side by
  side. In the research both kept files readable; the help the model had to choose was used
  less consistently ([docs/research.md](docs/research.md)).
- **[parinfer](https://shaunlebron.github.io/parinfer/)**'s indent mode is the idea behind the
  delimiter repair (closers follow from indentation). formwork's implementation is its own and
  narrower: it only adds or removes closers at line ends, in forms that do not read.

## Optional capabilities

All off by default, because the research found no benefit for them, or did not measure them.

| | switch on with | status |
|---|---|---|
| **Automatic verification**: the project's tests after the last change of a turn; one line when all pass, otherwise what is newly failing | `FORMWORK_VERIFY=batch`, your user configuration, or a project's `.formwork.edn` that you trust (`formwork trust`, or a trusted folder) | supported |
| **Automatic formatting** of changed forms | `{:format {:auto :finish}}` (or `:edit`, `:batch`) | supported; its effect on agents is unmeasured |
| `clj_eval`, `clj_test`: a persistent project REPL with safe reload; tests in a fresh process | `{:tools #{:eval :test}}` | supported |
| `clj_outline`, `clj_replace_form`, `clj_insert_form`: read and edit by top-level form | `{:tools #{:outline :replace-form :insert-form}}` | experimental |
| MCP server | `formwork mcp` | experimental |
| **The live loop**: the agent hears whether your running application loaded its edit, and gets what you pointed at with your next message | add `formwork-report` to your development alias and three calls to your watcher (below) | experimental, since 0.4.0; with no reporting process nothing changes |
| `clj_attached_eval`: the agent evaluates in *your* running process, through its nREPL, after you attach it in a terminal and admit the agent's session | the tool (your own configuration, `FORMWORK_TOOLS`, or the MCP server's arguments), then `formwork attach` in a terminal | experimental, since 0.5.0; Claude Code and Pi; Linux, and macOS (tested in CI); [docs/attach.md](docs/attach.md) |

### The live loop (experimental)

Your project keeps loading its own code, with its own watcher. A small library in your
development alias, `formwork-report`, writes down what that watcher and your tools observed, and
formwork's hooks carry it into the agent's turn. What 0.4.0 does:

- **Load results from your loader**: after the agent's edit, whether your running application
  loaded exactly that text or failed to (with your compiler's message and position), matched by
  content hash ("source revision identity"), never by time or file name.
- **Pointing**: your inspector, editor command or REPL names a place (`file:line:col`, a var, a
  namespace: shared addresses), and it arrives with your next message to the agent.
- **Several agents**: formwork keeps a registry of the agent sessions on the project; with more
  than one, your tool lets you choose, and a pointer without a destination goes to none.
- **Runtime observations reach the agent without being asked for**: next to the edit, or at the
  next hook when they come late.
- **Stop**: a failed load of the agent's own edit keeps the agent working once; nothing that
  formwork cannot attribute to the agent ever blocks it.

It is in your development alias only; your application and its production classpath never
see it. It is a git dependency at formwork's release tag, with no package of its own. 0.5.1,
0.5.2, 0.6.0, 0.7.0, 0.7.1, 0.8.0 and 0.9.0 changed only its version string, so its coordinate stays
`v0.5.0`:

```clojure
;; deps.edn
{:aliases
 {:dev {:extra-deps {io.github.mapidentity/formwork-report
                     {:git/url "https://github.com/mapidentity/formwork.git"
                      :git/tag "v0.5.0"
                      :git/sha "1a97fc9"
                      :deps/root "report"}}}}}
```

Then three calls in your watcher, and one in your inspector for pointing:
[report/README.md](report/README.md). Projects that do not do this see no change, apart from one
hook per prompt (about 80 ms, measured).

These capabilities are demonstrated (scripted runs in two real projects, and one run with two
real agents), not shown to make agents more accurate or developers faster: that is not
measured yet ([docs/loop-research-plan.md](docs/loop-research-plan.md)). A successful load says
the text loaded, not that the change works or that a fresh process would load it. The live loop
never connects to your application's nREPL; only attached evaluation does, after you attach the
process. Design and limits: [docs/loop-design.md](docs/loop-design.md).

### Attached evaluation (experimental)

`clj_eval` evaluates in a REPL that formwork starts. `clj_attached_eval` evaluates in **your own
running application**, with its live state, through its nREPL server. The second is a separate
tool, off until you switch it on ([docs/attach.md](docs/attach.md#1-switch-the-tool-on-once)).
Even then it does nothing until you have done two things in a terminal:
- authorized that one process (`formwork attach`);
- admitted the agent's session, there or, in Pi, in Pi's dialog.

```sh
formwork attach          # in the project, in a terminal: shows the process, asks, and admits sessions
formwork attach --off    # revoke
```

Things to know:
- **It is not read-only.** What the agent's code does happens in your process.
- formwork checks the process's identity with the operating system before each call.
- It evaluates in a scratch namespace of the agent's own, and refuses:
  - malformed code, instead of repairing it;
  - obvious loading and lifecycle calls;
  - changes of vars and namespaces outside the agent's scratch namespace.
- It never loads code, restarts or ends your process: your project keeps loading its own code.
- A result is an observation of one process at one moment, not verification.
- formwork is not a sandbox. Processes of your own user can get around its checks.

[docs/attach.md](docs/attach.md) has the details: supported harnesses and platforms, and the
security limits.

### Your running application's data

An agent with a shell can reach your running application by itself, with or without formwork:
- through its HTTP interface;
- through its nREPL port;
- through your terminal.

formwork's checks cover only attached evaluation. If agents work next to an application you keep
running, say in your project's instructions for agents (`CLAUDE.md`, `AGENTS.md`) whose data and
process it is. For example:

```markdown
The development application I keep running, its data and my terminal are mine. Change its data
or state only as far as the task asks, by any route, and put back what you change. Do not
restart, stop or replace it, and do not type into my terminal; ask me instead.
```

## Configuration

None is needed. To change what formwork found, the first of these that sets it wins:
1. a command-line option or `FORMWORK_*` variable;
2. the project's `.formwork.edn`;
3. the project's own tooling;
4. your `~/.config/formwork/config.edn`;
5. the defaults.

```clojure
;; .formwork.edn
{:verify {:auto :batch}                 ; needs `formwork trust` when it comes from the project
 :test   {:command ["make" "test"]}
 :format {:formatter :zprint}}
```

`formwork trust` is kept per project path and file content, outside the project. Where that
is lost (a rebuilt container, a fresh worktree), trust the folders your projects live in, in
your own configuration: `{:trust {:projects ["/workspace"]}}`, or `FORMWORK_TRUST=/workspace`.
Every `.formwork.edn` in them is then trusted, whatever it says, so name only folders whose
repositories you would trust.

Everything else (keys, precedence, trust, formatting, verification, monorepos, environment
variables, the full command line, state files) is in
[docs/configuration.md](docs/configuration.md). [SECURITY.md](SECURITY.md) lists what runs
project code, and when.

## When something is wrong

Run `formwork doctor` in the project (`/formwork` in Pi, `/formwork:doctor` in Claude Code).

| symptom | cause and remedy |
|---|---|
| `formwork needs Babashka (bb)` | install Babashka; `FORMWORK_BB` points at a `bb` elsewhere |
| doctor: `Executable: not installed` | no clj-kondo: `formwork setup`, put one on the `PATH`, or `FORMWORK_CLJ_KONDO=/path` |
| doctor: formatter `Available: no` | `formwork setup` in the project; for a program, put it on the `PATH` or correct `:format {:executable …}` |
| doctor: `Status: inactive` | no project file above this directory, and no projects below it in this repository: formwork checks only the Clojure files an agent edits here |
| `formwork test`: needs the Clojure CLI and a JDK | a JVM project on a machine without Java: install them, or set a test command that works here |
| the wrong test command | `{:test {:command [...]}}` in `.formwork.edn`; doctor shows where the current one comes from |
| `.formwork.edn` asks for automatic verification, and nothing runs | it waits for your consent: `formwork trust`, or trust the folder it is in (below) |
| doctor: "Decided by rule" | the project leaves a choice open; settle it in `.formwork.edn` |
| doctor: "Not followed, too large to follow" | a shell command's change to that file is not checked: split the file, or raise the limit with `{:files {:max-mb N}}` and accept slower checks ([large files](docs/configuration.md#large-files)) |
| doctor: `formwork` on the PATH is "ANOTHER installation" | an old checkout or link comes first on your `PATH`. The agent's shell runs that one (the hooks run their own). Remove or replace it: [docs/migration.md](docs/migration.md) |
| hooks time out | `formwork hook --batch-budget SECONDS`, or leave automatic verification off |

## Platforms and limits

| platform | status |
|---|---|
| Linux (x86-64) | tested: unit, end-to-end and library tests, locally and in CI; Pi 1.9.1 and Claude Code 2.1.346 installed from GitHub and run with a local model; the live loop in the interactive interfaces of Claude Code, Pi and Qwen Code 0.29.9 |
| macOS (Apple silicon) | unit, end-to-end and library tests pass in CI (GitHub's `macos-latest` runner); no harness tried there |
| Windows, WSL | expected to behave as Linux; not tested |
| Windows, native | not supported in this release |

Limits that apply everywhere:
- **Repair trusts indentation.** Lines wrapped in a new form *without re-indenting them* read as
  "the new form ends at once". The note shows the line, and the diagnostics usually flag the
  result. A missing *opening* delimiter looks like an extra closing one.
- **Missing or extra string quotes** are located, never repaired. On three code bases with one
  quote removed, formwork names the right line in 51–83% of cases (the reader's own position:
  9–21%).
- **Babashka runs** end at their deadline, but a stall is not analysed as it is on the JVM.
- **Other test commands.** A test command other than `bb …` or `clojure -M:test` runs with a
  deadline but without formwork's guard inside it.
- **Untested runners.** Leiningen and kaocha are supported through the commands formwork builds
  for them, but have not been run here.
- **ClojureScript**: repair, diagnostics and formatting, with tests only through the project's
  command.
- **Large files.** Files of 4 MB or more (before 0.7.1: 400 KB) are not followed: an edit
  tool's change to one is still checked, but a shell command's change is not noticed, and
  formatting at the end of a turn, automatic tests and other files' calls into it leave it out.
  `formwork doctor` names them, and the session's start says so once, with what to do: split
  the file, or raise the limit (`:files {:max-mb N}`) and accept slower checks, up to about 8 s
  per MB for each change ([large files](docs/configuration.md#large-files)).
- **What a change breaks in other files** is what clj-kondo sees there: calls with a wrong number
  of arguments, names that are gone or private. Not a changed return value, not the users of a
  deleted or renamed namespace, and not users in another module of a monorepo.
- **Shared directories.** Two sessions in the *same* directory share formwork's state. Use a
  git worktree per session.
- **Environment.** Test commands inherit the harness's environment, credentials included, as
  they would in a terminal.

## Development

```sh
bb test:setup           # once: the cljfmt and zprint libraries the tests use
bb test                 # unit tests
bb test:integration     # end to end: real projects, the real launcher, no Java on the PATH,
                        # plus reliability (concurrency, broken state, links, hangs, floods)
bb test:pi              # the Pi extension through Pi's extension API (needs Node.js and Pi; no model)
bb test:report          # formwork-report in Babashka and on the JVM, then as a git dependency
bb test/perf/overhead.clj        # formwork's own overhead on small, medium and large projects
bb test/perf/loop_overhead.clj   # the live loop's overhead in the hooks and in the project's process
bb --config bb.edn test/quality/runaway_strings.clj [DIR...]   # how well missing quotes are located
bb --config bb.edn test/quality/repair_replay.clj RESEARCH      # the research's judged repairs, repaired again
```

- [docs/DESIGN.md](docs/DESIGN.md): design decisions and their evidence.
- [CHANGELOG.md](CHANGELOG.md) and [RELEASING.md](RELEASING.md): changes, versioning and
  release steps.
- [SECURITY.md](SECURITY.md): security, and how to report a vulnerability.
- Layout:
  - `src/formwork/`: the core;
  - `resources/formwork/`: code that runs inside a project's process;
  - `adapters/`: harness glue;
  - `report/`: `formwork-report`, the library a project's development tools call (live loop);
  - `examples/loop/`: local patches that make conj-2026 and parens-to-production report, with
    the scripted runs used to test the loop;
  - `commands/`, `hooks/`, `.claude-plugin/`: the Claude Code plugin;
  - `package.json`: the Pi package;
  - `bin/formwork`: the launcher.

formwork began as the prototype of a research programme; its history up to the separation is in
[formwork-research](https://github.com/mapidentity/formwork-research) (see
[docs/migration.md](docs/migration.md)).

## License

[MIT](LICENSE). formwork bundles no third-party code. clj-kondo, cljfmt and zprint are fetched by
`formwork setup` and keep their own licenses.
