# Configuration and reference

formwork needs no configuration: it reads what the project already has. This page covers what
it reads, how to override it, and the command line.

## What formwork finds in a project

A directory is a Clojure project when it has `deps.edn`, `bb.edn`, `project.clj` (containing
`defproject`) or `shadow-cljs.edn`. formwork looks for one in the directory and in every
directory above it. Elsewhere it does nothing: no output, no state, no tools.

| | where formwork looks | used for |
|---|---|---|
| lint configuration | `.clj-kondo/` (config and imported configs) | diagnostics exactly as clj-kondo reports them for this project |
| formatter | `.cljfmt.edn`, `.cljfmt.clj`, `cljfmt.edn`, `:cljfmt` in `project.clj`; `.zprintrc`, `.zprint.edn`; a formatting task or script that names one | which formatter, with which settings |
| test command | `bb.edn` task `test`, `Makefile` target `test`, `deps.edn` alias `:test`, `lein test`, `package.json` script `test` | how the project tests itself |
| runtime | the project files above | Babashka, the Clojure CLI (JVM), Leiningen, or none |

`formwork doctor` shows what was found and what formwork will do with it. `formwork config`
shows every effective setting with the layer it came from.

```
Project: app
Root: /home/me/src/app

Runtime: Babashka — bb.edn
  bb: /usr/local/bin/bb; test paths: test

Linter: clj-kondo
  Config: .clj-kondo/config.edn
  Source: project
  Executable: /usr/local/bin/clj-kondo (PATH)

Formatter: cljfmt
  Config: .cljfmt.edn
  Source: project
  Installation: the cljfmt on the PATH: /usr/local/bin/cljfmt (version 0.16.6)
  Available: yes

Verification:
  Command: bb --init …/bb_test_guard.clj test
  Source: project

Formwork:
  Delimiter repair: enabled
  Incremental diagnostics: enabled (pushed: broken, suspicious)
  Formatter available: yes
  Automatic formatting: disabled (default)
  Automatic verification: disabled (default)
  Execution safeguards: enabled (deadline, bounded printing)
  Agent tools: none

Installation: formwork 0.4.0 in /home/me/.pi/agent/git/github.com/mapidentity/formwork
  `formwork` on the PATH: none

Status: ready
```

When the project leaves a choice open, formwork decides by a fixed rule, and `doctor` lists the
decision under "Decided by rule", with the setting that overrides it. Examples: two formatters
are configured and no formatting command names one; there are several test commands.

## Precedence

When something should differ from what formwork finds, the first of these that sets it wins:

1. **Invocation**: command-line options and `FORMWORK_*` environment variables.
2. **`.formwork.edn`** in the project (or module) root.
3. **The project's tooling** (above).
4. **Your preferences**: `$XDG_CONFIG_HOME/formwork/config.edn`
   (default `~/.config/formwork/config.edn`).
5. **Defaults**.

`.formwork.edn` and the user file only control *integration*: what runs automatically, which
command, which formatter. Lint rules stay in `.clj-kondo/` and formatting rules in the
formatter's own file. formwork never duplicates them.

## `.formwork.edn`

```clojure
{:verify {:auto :batch}                 ; :off (default) | :batch (end of turn) | :each (every change)
 :test   {:command ["make" "test"]}     ; instead of the discovered command
 :format {:formatter :zprint            ; :cljfmt (default) | :zprint | :none
          :executable ["zprint"]        ; the formatter's own program (needs `formwork trust`);
                                        ; false: none, a library formats
          :auto :finish                 ; :off (default) | :edit | :batch | :finish
          :command ["bb" "fmt"]}        ; the project's command for `formwork format --project-command`
 :lint   {:enabled true                 ; false: no diagnostics
          :report #{:broken :suspicious}} ; what is pushed: by kind (default; also :style)
                                        ; or by the project's levels: #{:error :warning}
 :tools  #{:eval :test}                 ; also :outline :replace-form :insert-form
 :runtime :auto                         ; :jvm | :lein | :bb | :none
 :loop   {:enabled true                 ; read what the project's processes report (experimental)
          :wait-ms 2000                 ; wait after an edit for the project's load, 0-10000
          :stop :block}                 ; :block | :report | :off: a failed load at Stop
 :files  {:max-mb 4}}                   ; Clojure files this large or larger are not followed
```

`:attached-eval` (`clj_attached_eval`, [attach.md](attach.md)) is taken only from:
- your own configuration (`~/.config/formwork/config.edn`);
- `FORMWORK_TOOLS`;
- `formwork mcp --tools`, which a project's `.mcp.json` may use to offer the tool.

formwork ignores it in a repository's `.formwork.edn`, trusted or not. Switching the tool on
authorizes nothing: the developer still attaches the process and admits each session in a
terminal ([attach.md](attach.md)). The MCP server offers the tool only under Claude Code.

Configuration keys may still change before 1.0. A change is listed in the
[changelog](../CHANGELOG.md).

## Trust: who may switch on automatic test runs

Automatic verification runs the project's test command without anyone asking for it, so a
repository cannot switch it on for you. The same holds for a formatter program named in
`.formwork.edn` (`:format {:executable …}`): formwork would run it on every formatting.

- **A project's request**: `{:verify {:auto …}}` or `{:format {:executable …}}` in
  `.formwork.edn` takes effect only after
  `formwork trust` in the project (`/formwork trust` in Pi, `/formwork:trust` in Claude Code).
  Trust covers the file's content as it is at that moment. A changed file needs trusting again,
  and `formwork trust --remove` withdraws it. Until then, `doctor` shows the request.
- **Your own choice**: `FORMWORK_VERIFY=batch`, or `{:verify {:auto :batch}}` in your user
  configuration (and `FORMWORK_FORMAT_EXECUTABLE`, or `:format {:executable …}` there). This
  works anywhere, without trust.
- **Folders you trust** (since 0.7.0): every `.formwork.edn` inside them is trusted, at any
  content, without `formwork trust`. Set them in your user configuration:

  ```clojure
  ;; ~/.config/formwork/config.edn
  {:trust {:projects ["/workspace" "~/src"]}}   ; or {:trust {:projects :all}}
  ```

  or in the environment: `FORMWORK_TRUST=/workspace:/home/me/src` (folders separated by `:`),
  `FORMWORK_TRUST=all`, or `FORMWORK_TRUST=none`. The variable replaces the configuration's
  list. A folder must be an absolute path (`~/` is your home directory); `formwork doctor`
  lists the folders and names the entries it ignored. A folder covers everything below it,
  through links too.

`formwork trust` is recorded in `$XDG_CONFIG_HOME/formwork/trusted.edn`, by the file's path and
content. That record is lost when the configuration folder is (a rebuilt container, a fresh
cloud session), and a new worktree is a new path. Trusted folders depend on neither, so use
them where that happens. They trust **everything you clone or download into them**: a
repository there can switch on automatic test runs and name a formatter program, as if you had
trusted it. Name only folders whose repositories you would trust one by one.

A repository cannot trust itself: formwork ignores `:trust` in `.formwork.edn` (doctor says
so). `formwork doctor` and `formwork config` show what trusted a setting ("trusted by").
[SECURITY.md](../SECURITY.md) lists everything that runs project code, and when.

## Formatting

Formatting is off unless you ask for it. formwork does not define a style.

- **Which formatter**: the one the project configures (cljfmt or zprint, with the project's
  settings). Without one, cljfmt with its standard settings. Override with `:format/formatter`
  or `FORMWORK_FORMATTER`.
- **What it touches**: only the top-level forms changed in this session (`--all`: whole files),
  and only their layout. A formatted form whose tokens differ from the original (reordered
  requires, for instance) is left alone and reported.
- **When**: on request (`formwork format`), or automatically with `:format {:auto …}`:

  | value | when |
  |---|---|
  | `:edit` | after each edit |
  | `:batch` | after the last edit of a turn |
  | `:finish` | when the agent finishes |

  Automatic formatting changes text the model may hold in its context, and its effect on agents
  has not been measured (see [research.md](research.md)).
- **The project's own command**: `formwork format --project-command` runs the project's
  formatting task (or `:format {:command …}`) for the whole project.

### Which installation

formwork formats a form as the project's own formatting would leave it, so it uses the
formatter's version the project uses. It takes the first of these that applies:

1. **A program you name**: `:format {:executable ["zprint"]}` (or a path, which in
   `.formwork.edn` is relative to that file), or `FORMWORK_FORMAT_EXECUTABLE`. From a
   repository's `.formwork.edn` only after `formwork trust`.
2. **A version the project declares**: `zprint/zprint`, `dev.weavejester/cljfmt` or
   `cljfmt/cljfmt` with a Maven version in `bb.edn`, `deps.edn` (its `:deps`, then its aliases)
   or `project.clj` (its `:dependencies`, then its profiles). The first one found is used, and
   `doctor` lists the others. formwork loads it as a library, but only after `formwork setup`
   in a project that declares it. Setup fetches it from Clojars when it is missing and records
   its jar. The project chose that version, and its own dependency resolution can put any jar
   under that name in your local Maven repository. A different jar under that version needs
   setup again.
3. **The formatter's program on the `PATH`**: `zprint` or `cljfmt`.
4. **formwork's own library**: cljfmt 0.13.1 or zprint 1.3.0, which `formwork setup` fetches.

`doctor` shows which one, under "Installation", with a program's version.
`:format {:executable false}` or `FORMWORK_FORMAT_EXECUTABLE=none` leaves programs out: a
library formats.

A program runs once per changed form. It reads the form on its input and writes the result on
its output, in a private directory of formwork's, so it finds no project file by itself. The
project's settings reach it only as data formwork read:
- **zprint:** the options map, on its command line. formwork refuses options that hold a list
  or a symbol, because zprint's command line evaluates them.
- **cljfmt:** `--config` with the project's file. A `.cljfmt.edn` is passed as it is. A
  `.cljfmt.clj` never is, because cljfmt reads a `.clj` configuration with `#=` evaluation on.
  formwork reads it with evaluation off and passes its own copy of the data.

Nesting notes use the same installation to tell the formatter's layouts from mistakes.

In a monorepo, each module's files are formatted with the module's installation: a version a
module declares applies to its files, and `formwork setup` is run in that module. One version
of a library can be loaded per formwork process, so a `formwork format` run over modules that
declare different versions formats with the first file's version and says why it left the
other files. A file formatted with another installation than the first file's names it.

## Verification

- **Which command.** The first that exists:
  1. `.formwork.edn`;
  2. a `test` task in `bb.edn`;
  3. a `test` target in the `Makefile`;
  4. the `:test` alias in `deps.edn`;
  5. `lein test`;
  6. a `test` script in `package.json`.
- **Safeguards.**
  - A `bb` command runs with formwork's guard loaded (`bb --init`), and `clojure -M:test` with
    the JVM guard: deadline, bounded printing, and on the JVM a report of what each thread
    waits for.
  - Other commands run as they are, with a deadline.
  - Single tests (`formwork test NS/VAR`) use the runtime's own runner.
- **When.** On request (`formwork verify`, `formwork test`), or automatically after the last
  change of a turn (`:batch`) or after each change (`:each`); see Trust above. The report says
  what is *newly* failing or passing.
- **Slow suites.** Automatic verification switches itself off after a run longer than 45 s.
  For harnesses that wait only a limited time for a hook, use
  `formwork hook --batch-budget SECONDS`.

**Babashka projects** (`bb.edn` only) need nothing but Babashka. **JVM projects** (`deps.edn`,
`project.clj`) need a JDK and the Clojure CLI or Leiningen *to run their tests and REPL*.
Without them, everything that does not run project code still works (repair, diagnostics,
formatting), and `formwork test` says what is missing. Babashka is never used in place of the
JVM for a JVM project.

## Large files

formwork follows the Clojure files (`.clj`, `.cljs`, `.cljc`, `.cljd`, `.bb`, `.edn`) smaller
than 4 MB. A larger one is left out:
- an edit tool's change to it is checked, as any file's;
- a shell command's change to it is not noticed: it is neither repaired nor linted, and a stop
  with it unreadable is not held;
- formatting at the end of a turn leaves it out, and a change to it alone does not start the
  automatic tests;
- other files' calls into it are not checked against it.

`formwork doctor` shows the limit and names the files above it, and the session's start says so
once for each set of files. Both suggest what to do:
- **split** the file into smaller ones;
- or **raise the limit** and accept slower checks: `:files {:max-mb N}` in `.formwork.edn` or
  your own `config.edn`, or `FORMWORK_FILES_MAX_MB=N`. N is in MB (1,000,000 bytes) and may be a
  fraction: `{:files {:max-mb 0.5}}`. A file of N MB or more is not followed.

Checking a change to a large file costs up to about 8 s per MB on a development machine: clj-kondo
reads the text before and after, and the nesting rule reads the whole file. A shell command's
change to a 4 MB file took 34 s. The hooks after a tool may run for 300 s (since 0.8.0; Claude
Code's default is 60 s), so a limit above 30 MB can make a check take longer than that: the
harness then stops it, and that change goes unchecked. `doctor` warns about such a limit. In a
monorepo, the setting where the session starts (the root's `.formwork.edn`, or yours) applies.
The setting runs nothing, so it needs no `formwork trust`.

## Monorepos and nested repositories

- **Modules.** Each file belongs to the nearest directory above it with a project file (its
  module). Configuration, diagnostics and test commands are per module, and `formwork verify`
  runs the tests of each module with changes.
- **One session for all of them.** What formwork remembers at session start (the snapshot that
  tells new findings from old ones) is kept for the directory the agent starts in, and covers
  the modules below it. A file is checked with its own module's configuration and clj-kondo
  cache, and named from there in the notes (`app/src/app/core.clj`). What a change breaks in
  other files is looked for in the same module only.
- **A monorepo root without a project file** is taken on when it is inside a git repository and
  has 1 to 20 projects at most four levels below it (nested repositories are not looked into):
  `formwork doctor` there says `Status: active (monorepo root)` and lists them, and
  `formwork config --json` gives them as `modules`. More projects than that, or none, and it is
  treated as any other directory: only edited Clojure files are checked.
- **Nested repositories.** A nested git repository (a submodule, a vendored checkout, a
  worktree inside the project) is another project, and its files are left to it.

## The live loop (experimental)

Experimental, since 0.4.0. When a process of the project reports through the
`formwork-report` library ([report/README.md](../report/README.md)), formwork tells the agent
whether the project's own loader loaded its edit, and attaches what the developer pointed at in
the running application to their next message. With no reporting process nothing changes. The
design, the rules and their limits: [loop-design.md](loop-design.md).

- `:loop {:enabled false}` or `FORMWORK_LOOP=off`: formwork does not read the reports.
- `:loop {:wait-ms N}` (`FORMWORK_LOOP_WAIT_MS`): how long an edit's hook waits for the load
  report, when a running process watches the file.
- `:loop {:stop :report}` (`FORMWORK_LOOP_STOP`): at Stop, tell the agent about a failed load of
  its own text instead of keeping it working; `:off` says nothing then.
- None of these runs project code, so none needs `formwork trust`.
- `formwork doctor` lists the reporting processes of the project, their last load, and the
  agent sessions formwork knows of there.
- `FORMWORK_REPORT=off` in the application's environment switches the library off.
- **Several agent sessions.** The hooks note each session in a registry the project's tools can
  read (`report/sessions`), so a tool can let the developer choose where a pointer goes. A
  pointer without a chosen session goes to a session only when it is the only one; otherwise
  to none, and the developer is told. Name a session for those tools with
  `FORMWORK_SESSION_LABEL=…` in the environment you start the harness in (Pi: `pi --name`). The
  example settings pass `--harness` and add a `SessionEnd` hook; settings copied before need
  both for the registry to name the harness and to know when a session ended.

## Environment variables

| variable | effect |
|---|---|
| `FORMWORK_VERIFY` | `off`, `batch`, `each` |
| `FORMWORK_TRUST` | folders (separated by `:`) whose `.formwork.edn` is trusted at any content, `all`, or `none`; replaces `:trust` in your configuration |
| `FORMWORK_FORMAT_AUTO` | `off`, `edit`, `batch`, `finish` |
| `FORMWORK_FORMATTER` | `cljfmt`, `zprint`, `none` |
| `FORMWORK_FORMAT_EXECUTABLE` | the formatter's program (a command), or `none`: a library formats |
| `FORMWORK_TOOLS` | comma list of agent tools, or `none` |
| `FORMWORK_RUNTIME` | `auto`, `jvm`, `lein`, `bb`, `none` |
| `FORMWORK_CLJ_KONDO` | a path to clj-kondo, or `none` |
| `FORMWORK_BB` | the `bb` to use |
| `FORMWORK_STATE_DIR` | where state is kept (also read by `formwork-report`) |
| `FORMWORK_LOOP` | `off`: do not read the project's reports (experimental) |
| `FORMWORK_LOOP_WAIT_MS` | the wait after an edit for the project's load report, 0–10000 |
| `FORMWORK_LOOP_STOP` | `block`, `report`, `off` |
| `FORMWORK_FILES_MAX_MB` | Clojure files this many MB or larger are not followed (default 4) |
| `FORMWORK_SESSION_LABEL` | the live loop: a name for this agent session, shown to the project's tools |
| `FORMWORK_BIN` | Pi only: the launcher the extension runs instead of its own |

## Command line

```
formwork doctor | config | setup | version
formwork trust [--remove]           let this project's .formwork.edn switch on automatic verification
                                    (or trust folders: :trust in your config.edn, FORMWORK_TRUST)
formwork after-edit FILE            check one changed file: repair, new diagnostics
                                    (--before OLDFILE: its text before the edit; - for stdin;
                                    --session ID: the agent session, for the live loop)
formwork snapshot                   remember all Clojure files (session start)
formwork after-command              the same check for everything changed since
formwork verify                     run the tests if files changed since they last ran; report what is new
formwork check FILE...              report only; changes nothing
formwork fix FILE...                delimiter repair only
formwork format [FILE...]           format the forms changed this session (--all: whole files)
formwork test [all | NS | NS/VAR]   fresh process, condensed report
formwork eval [CODE] [--ns NS]      persistent project REPL
formwork outline PATH               forms of a file / namespaces of a directory
formwork replace-form FILE NAME     new code on stdin
formwork insert-form FILE [--before NAME | --after NAME]
formwork guard on | off | status    JVM: the guard for every test run of this user
formwork hook                       Claude-Code-style hook adapter (--harness NAME, --label TEXT:
                                    how the live loop's session registry names the session)
formwork mcp                        MCP server (stdio, experimental)
formwork attach [--to RUNTIME] [--hours N]
                                    in a terminal: let agents evaluate in the project's running
                                    process; --admit, --ack, --status, --off (docs/attach.md)
```

- `--json` gives every result as JSON, and `--project DIR` sets the project root.
- Exit status:
  - 0: nothing to do, or done;
  - 1: the agent should look at this;
  - 2: usage error;
  - 3: formwork itself failed.
- `formwork hook` exits 0 or 1 only, so a failure inside formwork never blocks the agent.
- The form tools, `outline` and `format FILE` act only on files inside the repository (or,
  outside one, the project) they were started in.

**Other harnesses**:
- **Command hooks** (Qwen Code, Codex CLI, Claude Code without the plugin): `formwork hook`
  reads the hook event on stdin and answers in the hook protocol. Example settings are in
  `adapters/`.
- **MCP** (experimental): `{"mcpServers": {"formwork": {"command": "formwork", "args": ["mcp"]}}}`.
  An MCP server cannot see edits made with the client's own tools, so it runs the pending checks
  before each of its own tool calls. Prefer hooks or an extension where the harness has them.
- **Anything else**: call `formwork after-edit FILE` after an edit (with `--before` when the
  harness has the text from before it), `formwork after-command` after a shell command or any
  other tool that may change files, and `formwork verify` at the end of a turn, and append what
  they print to what the model reads.
- **Tools of MCP servers** are matched by the example hook settings (`mcp__.*`). formwork treats
  them as commands: it checks what changed on disk, whatever paths their arguments name.

## State and files

- **Inside the project**: nothing, with one exception. When the project already has
  `.clj-kondo/.cache`, clj-kondo's analysis cache is kept there, as any clj-kondo run in the
  project does.
- **Per project**, under `~/.cache/formwork/<name>-<hash>/` (`$XDG_CACHE_HOME` is respected; on
  Windows `%LOCALAPPDATA%\formwork`; `FORMWORK_STATE_DIR` overrides):
  - the file snapshot used for deltas;
  - the discovery cache;
  - otherwise the clj-kondo cache;
  - what the agent has been told;
  - the REPL's connection file;
  - per agent session, the revisions of the files it changed (the live loop, `loop/`).
- **Per user**, `~/.cache/formwork/loop/` (the same base directory; mode 0700, files 0600):
  what the project's processes report through `formwork-report`, one file per process, and
  which session took which pointer. Deleted seven days after a process ended.
- **Attached evaluation** (experimental): the grants in `~/.config/formwork/attach.edn` (0600),
  and under `~/.cache/formwork/attach/` a metadata log, a lock per process, the sessions
  formwork opened and the marker of an uncertain evaluation ([attach.md](attach.md)).
- **Robustness**: state files are written atomically, and concurrent formwork processes for one
  project take turns. Damaged or unwritable state is ignored, and formwork then works without
  it.
- **Large projects**: the first cross-namespace analysis runs in the background.
- **The REPL** ends with `formwork repl-stop` or after 30 minutes without a request.

**Downloads** happen only in `formwork setup`: clj-kondo into Babashka's pod repository
(`~/.babashka/pods`) and the formatter library into `~/.m2`. After that, formwork needs no
network.
