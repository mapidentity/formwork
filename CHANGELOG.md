# Changelog

formwork follows [semantic versioning](https://semver.org) with the pre-1.0 rules described in
[RELEASING.md](RELEASING.md): until 1.0, a minor release (0.x.0) may change interfaces,
configuration keys and behaviour, and says so here under **Breaking**.

## 0.9.0 — 2026-12-31

formwork says what a change breaks in other files, and a command that changes several files no
longer brings errors that are not there.

### Added

- **Callers a change breaks in other files.** Give a function another number of arguments,
  rename it, remove it or make it private, and the note after that edit or command names the
  places that still use the old one:

  ```
  clj-kondo found 1 new problem in other files, caused by the change to src/app/a.clj:
    src/app/b.clj:5:18 error: app.a/total is called with 1 arg but expects 2
  ```

  Until now nothing said so: a file was checked only when it changed itself, and by then the
  error counted as old. It covers what will not compile or run, in the same module, and what the
  change caused, not what was there before. It also covers a caller written before its function.
  It follows `:lint {:enabled .. :report ..}`; there is no new setting. **[tested]**

  Checked on clojure-lsp's sources against clj-kondo on all files before and after: 100 random
  functions renamed or given one more argument broke 374 places in 85 cases. The notes named
  the same places in all 100. **[measured]**

### Fixed

- **A command that changed several files could report errors that were not there**: with a
  function added or renamed in one file and used in another, the user was sometimes checked
  against the definitions from before the command ("Unresolved var"). Replaying 60 commits of
  clojure-lsp as one command each, 46 of the 53 errors 0.8.0 reported were not there, in 14
  commits. Now all 7 reported are there, and none is missed. **[measured]**

- **Checks at the same time could lose one's diagnostics** ("clj-kondo failed"): clj-kondo gives
  up after about 1.5 s when other runs hold its cache. formwork now tries again. With 12 to 100
  checks at once, 16 of 322 were lost with 0.8.0, and none now. **[measured]**

### Changed for existing users

- An edit that adds or changes a public var takes about 0.1 to 0.2 s longer in a project of 2,800
  files; an edit to a function's body takes as long as before. A command that changes public
  vars in 12 files or more there takes about 1.2 s longer. **[measured]**
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

- Not seen: a changed return value, users of a namespace or file that is gone or renamed, users
  in another module of a monorepo, and what clj-kondo cannot tell (`resolve`, vars re-exported
  by a macro).
- A caller that is still broken is named once, at the change that broke it, and does not hold the
  agent's stop.
- After a command, the first 12 changed files are checked, as before.
- Those of [0.8.0](docs/releases/v0.8.0.md#known-limitations) still apply.

## 0.8.0 — 2026-12-28

The size limit of the files formwork follows is a setting, and formwork says what to do about a
file above it.

### Added

- **`:files {:max-mb N}`**, or `FORMWORK_FILES_MAX_MB=N`: Clojure files of N MB or more are not
  followed (default 4, as in 0.7.1). Set it in `.formwork.edn` or your own `config.edn`. It runs
  nothing, so it needs no `formwork trust`. See
  [large files](docs/configuration.md#large-files). **[tested]**
- **What to do about a file above the limit.** `formwork doctor` and the notice at the session's
  start say it: split the file into smaller ones, or raise the limit and accept slower checks,
  with the setting that covers the largest file, such as `{:files {:max-mb 5}}`. For a file above
  30 MB they suggest splitting only. **[tested]**
- `doctor` shows the limit and where it comes from ("Followed files: smaller than 4 MB
  (default)"), and warns when it is above 30 MB. `formwork config` shows `files/max-mb`.

### Changed for existing users

- **The hooks after a tool may run for 300 s**, so that a raised limit gets its checks: a change
  to a large file costs up to about 8 s per MB to check. They had 60 s (Claude Code's default,
  and Qwen Code's example settings) and 120 s in Pi. This applies to the Claude Code plugin,
  Pi's extension and the example settings in `adapters/`. Settings copied from `adapters/`
  earlier keep their timeouts: give `PostToolUse` and `PostToolUseFailure` `"timeout": 300`.
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

- In a monorepo, the setting where the session starts (the root's `.formwork.edn`, or yours)
  applies to the whole session.
- The cost per MB, and so the 30 MB that fits a hook's 300 s, was measured on one machine, on
  generated code.
- Those of [0.7.1](docs/releases/v0.7.1.md#known-limitations) still apply.

## 0.7.1 — 2026-12-28

Large namespaces are followed: the size limit is 4 MB instead of 400 KB, and the files above it
are named.

### Fixed

- **A Clojure file of 400 KB or more was left out of most of what formwork does**, since 0.2.0.
  Only an edit tool's change to it was checked. **[tested]**
  - A shell command's change to it (`sed`, a script) was not noticed, so it was neither repaired
    nor linted, and a stop with it unreadable was not held.
  - Formatting at the end of a turn left it out, and a change to it alone did not start the
    automatic tests.
  - Other files' calls into it were not checked against it (a wrong number of arguments, a
    function it does not define): its analysis never reached clj-kondo's cache at session start.

  The limit was meant for generated code and data dumps, but a project's central namespace can
  be larger, and nothing said a file was left out. The limit is now 4 MB, and files at or above
  it are named: by `formwork doctor`, and once in a notice at the session's start.

### Changed for existing users

- Files from 400 KB to 4 MB are checked after a shell command changes them, formatted at the end
  of a turn when formatting is on, start the automatic tests when they change, and are analysed
  at session start. Checking a change to a large file takes time: up to about 8 s per MB on a
  development machine, 34 s for a shell command's change to a file just under 4 MB that needed a
  repair. An edit tool's change to such a file took as long before. **[measured]**
- The session's start can show a new notice, once for the same set of files, naming the Clojure
  files of 4 MB or more.
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

- A file of 4 MB or more is still followed only through an edit tool's change to it.
- Checking a change to a file of several MB takes seconds, tens of seconds near the limit, in the
  hook that runs after the tool.
- Those of [0.7.0](docs/releases/v0.7.0.md#known-limitations) still apply.

## 0.7.0 — 2026-12-28

Trust that survives a rebuilt container: folders you trust in your own configuration.

### Added

- **Trusted folders.** A `.formwork.edn` that asks for something that runs project code
  (automatic verification, a formatter program) needed `formwork trust` in each project. That
  trust is recorded under `~/.config/formwork` by the file's path and content, so it was lost
  with a rebuilt container or a fresh cloud session, and a new worktree needed it again. Now
  your own configuration can trust folders: every `.formwork.edn` in them is trusted, at any
  content, without `formwork trust`. **[tested]**

  ```clojure
  ;; ~/.config/formwork/config.edn
  {:trust {:projects ["/workspace" "~/src"]}}   ; or {:trust {:projects :all}}
  ```

  - `FORMWORK_TRUST` sets the same, for environments without a lasting configuration folder:
    folders separated by `:`, `all`, or `none`. It replaces the configuration's list.
  - A folder must be an absolute path (`~/` is your home directory). It covers everything below
    it, by path component (`/work` does not cover `/workspace`), through links too.
  - `formwork doctor` lists the trusted folders and the entries it ignored, and says what
    trusts the project's `.formwork.edn`. `formwork config` and its JSON show "trusted by" next
    to each setting that needed it.
  - `formwork trust` and `formwork trust --remove` say when a folder trusts the file anyway.
  - **A repository cannot trust itself.** formwork ignores `:trust` in `.formwork.edn`, and
    `doctor` says so. See [trust](docs/configuration.md#trust-who-may-switch-on-automatic-test-runs).

### Changed for existing users

- Nothing changes until you set `:trust` or `FORMWORK_TRUST`. `formwork trust` works as
  before.
- `formwork config --json` gives a `trusted-by` field for a setting from `.formwork.edn` that
  needed trust.
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

- A trusted folder trusts everything you clone or download into it: a repository there can
  switch on automatic test runs and name a formatter program, and stays trusted when its
  `.formwork.edn` changes. Name only folders whose repositories you would trust one by one.
- `FORMWORK_TRUST`, like every `FORMWORK_*` variable, counts as your own choice wherever it is
  set, including by a harness that lets a project set environment variables for its hooks.
  **[judgment]**
- Those of [0.6.0](docs/releases/v0.6.0.md#known-limitations) still apply.

## 0.6.0 — 2026-12-20

formwork formats with the project's own formatter installation, and "new" means new since the
session began.

### Added

- **The project's own formatter version.** formwork formats a changed form, and judges a nesting
  note, with the first of these that applies **[tested]**:
  1. a program you name with `:format {:executable [...]}` or `FORMWORK_FORMAT_EXECUTABLE`;
  2. a version of cljfmt or zprint the project declares in `bb.edn`, `deps.edn` or
     `project.clj`, loaded as a library;
  3. the formatter's program on the `PATH` (`zprint`, `cljfmt`);
  4. formwork's own library, as before.

  Until now formwork always used its own pinned version, and a project at another version could
  see forms laid out differently from its own formatting. `doctor` shows the installation, with
  a program's version. See [which installation](docs/configuration.md#which-installation).
  - A program runs in a private directory and gets the project's settings only as data.
    formwork refuses zprint options that hold code, and never passes cljfmt a `.clj`
    configuration file (cljfmt would evaluate `#=` in it), only its own copy of the data.
  - A program named in a repository's `.formwork.edn` needs `formwork trust`, like automatic
    verification.
  - A declared version is loaded only after `formwork setup` in that project. Setup records
    its jar, because the project's own dependency resolution can put any jar under that version
    in `~/.m2`.

### Fixed

- **"New" now means new since the session began**, after a shell command as after an edit. A
  file put back as the session found it, by `git checkout` or `git stash` for instance, reported
  its old nesting notes and clj-kondo findings as new, because formwork compared it only with
  the text it saw last. Now a note or finding the file already had when the session began is not
  reported either. A file a command creates is checked against nothing. **[tested]**
- **A nesting note names its file**: "Check the nesting in src/app/core.clj — …". After a command
  that changed several files, the note did not say which one it meant. **[tested]**

### Changed for existing users

- **A zprint or cljfmt program on your `PATH` now formats**, in place of formwork's library, in
  projects that declare no version. `:format {:executable false}` or
  `FORMWORK_FORMAT_EXECUTABLE=none` keeps the library.
- **A project that declares its formatter's version** formats with it after `formwork setup`.
  Until then, `doctor` shows the formatter as not available, `formwork format` stops with the
  same message, and a zprint project gets no nesting notes.
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

- Only a Maven version counts as declared (`:mvn/version`). A formatter declared as a git or
  local dependency is not recognized, and the next installation in the order is used.
- One version of a formatter library can be loaded per formwork process. A run that formats two
  modules declaring different versions formats the first and says why it skipped the second.
- The real zprint and cljfmt programs were tried on Linux only. CI runs the same tests on macOS
  with stand-in scripts.
- Those of [0.5.1](docs/releases/v0.5.1.md#known-limitations) still apply to attached
  evaluation, which stays experimental and off by default.

## 0.5.2 — 2026-12-19

A maintenance release: zprint 1.3.0.

### Changed

- **zprint 1.3.0** (was 1.2.9), in projects that format with zprint. zprint's changelog for
  1.3.0 lists fixes for styles that could delete or corrupt code, and two changes of layout:
  tagged literals, and a multi-line list, vector or set that no longer joins a line already
  holding elements (`:wrap-multi?` is now off by default). **[read]** formwork's suites pass
  unchanged with it, and zprint still loads in about 130 ms in Babashka. **[tested]**
  - **Upgrade:** run `formwork setup` again in a zprint project. Until then, `formwork doctor`
    shows the formatter as not available and names zprint 1.3.0, and `formwork format` stops
    with the same message **[tested]**; nesting notes are not given there either **[read]**.
  - As before, formwork formats with its own pinned zprint: a project that runs zprint itself
    at another version (1.2.9, say) may see a few forms laid out differently. **[judgment]**

### Changed for existing users

- Projects that format with zprint run `formwork setup` once more (above).
- formwork-report is unchanged apart from its version string. Projects can keep their `v0.5.0`
  coordinate.

### Known limitations

Those of [0.5.1](docs/releases/v0.5.1.md#known-limitations) still apply: attached evaluation's
safeguards are textual checks, not a sandbox, and the application's state is not guarded.

## 0.5.1 — 2026-12-18

A maintenance release of attached evaluation's safeguards.

### Fixed

- **Attached evaluation judges a change of a var or a namespace by its target.** Agent runs
  showed two faults in 0.5.0:
  - `ns-unmap`, sent from the agent's scratch namespace, was accepted for any namespace, so a
    call could remove a var of the application;
  - `alter-var-root` and `intern` were refused even on the agent's own scratch definitions.

  The calls judged this way:
  - `alter-var-root`, and `alter-meta!` and `reset-meta!` of a var;
  - `intern`, `ns-unmap` and `ns-unalias`;
  - the methods of `clojure.lang.Var` and `clojure.lang.Namespace` that do the same.

  They are accepted in the agent's own scratch namespace: written as `*ns*` or by its full name,
  a var defined in the same call, or a var named in full. Anywhere else they are refused, and so
  are targets the code's text does not show. The refusal says why, and names the scratch
  namespace.
- Removing a namespace through `clojure.lang.Namespace/remove` is refused, as `remove-ns` was.

### Changed

- **Two more refusals** in attached evaluation:
  - `with-redefs` and `with-redefs-fn` of vars outside the scratch namespace. They redefine a
    var for every thread of the developer's process while their body runs.
  - Reflection with `.setAccessible`, which opens private fields and methods of the
    application's or Clojure's objects.
- **`clj_attached_eval`'s description** tells the agent that the application's data and state
  are the developer's. The agent changes them only as far as the task asks, by any route
  (attached evaluation, the application's HTTP interface or the developer's terminal), and puts
  back what it changes.
- **The README** has a new section, "Your running application's data": a suggested paragraph
  for a project's agent instructions. It is for any agent with a shell, which can reach a running
  application with or without formwork.

### Changed for existing users

- Agents may see refusals they did not see before. Examples:
  - an application var removed with `ns-unmap`;
  - `with-redefs` of an application or `clojure.core` function;
  - reflection into private fields.
- A stale var stays the developer's to remove. It is reported, never repaired, as before.
- An unqualified var that an earlier call defined in the scratch namespace is now named in full
  when it is changed (`#'formwork.scratch.s…/name`).
- formwork-report is unchanged apart from its version string. Projects can keep `v0.5.0`.

### Known limitations

The safeguards that remain incomplete:
- **Textual checks, not a sandbox.** The refusals read the code as written. Code can make the
  same changes indirectly: `eval` of a form it builds, `resolve` and then a call, a function of
  its own, or Java interop other than `.setAccessible`.
- **The application's state is not guarded.** Changes through its atoms, agents and refs
  (`reset!`, `swap!`, `send`) are accepted by design, and so are calls of its own functions.
  The lifecycle check goes by the name only, so a function that reseeds or resets state under
  another name passes. The tool's description asks the agent to change only what the task needs
  and to put back what it changes. That is guidance, not a check, and its effect is not
  measured.
- **Other routes are outside formwork:** requests to the application's HTTP interface, and
  anything the agent does from a shell (an nREPL client of its own, the developer's terminal).
- **Scratch definitions stay** in the developer's process until it restarts. formwork removes
  nothing, not even the scratch namespaces.
- **Not yet tried with agents.** 0.5.1's refusals were tested against real nREPL servers, not in
  agent sessions with a model.
- The rest as in 0.5.0: experimental, off by default; Windows refused; Qwen Code and other MCP
  clients are not offered the tool; each session is admitted on its own.

## 0.5.0 — 2026-12-14

### Added

- **Attached evaluation (experimental, off by default):** `clj_attached_eval` lets an agent
  evaluate code in the developer's own running process, through its nREPL. Supported in Claude
  Code and Pi, on Linux and on macOS (macOS tested automatically in CI only). Before it can be
  used:
  - the developer switches the tool on;
  - the developer attaches the process in a terminal (`formwork attach`);
  - the developer admits each agent session, in the terminal or, for Pi, in Pi's own dialog.

  How it works:
  - The operating system confirms the process's identity before every call: the listening
    socket, and the server side of formwork's own connection. A restart or another process on
    the port withdraws the grant.
  - Each call runs in a session of its own, in the agent's scratch namespace, and that session
    is closed afterwards. Calls into one process run one at a time.
  - Every call ends with one of these outcomes: refused, completed, exception, interrupted,
    unconfirmed or connection lost. After the last three, nothing more is evaluated until the
    developer has checked and acknowledged (`formwork attach --ack`). Nothing is retried.
  - Malformed code is refused with the reader's message and none of it is sent. It is not
    repaired. Each form is sent exactly as written.
  - Obvious loading, lifecycle, dependency and process-ending calls are refused. These refusals
    are safeguards, not a sandbox.
  - The log keeps metadata only.

  A grant lasts 24 hours by default, 7 days at most. Revoking it (`formwork attach --off`)
  stops later calls and undoes nothing. A project's `.mcp.json` may register the tool. That
  makes it visible and authorizes nothing: no project file can grant, admit, extend or weaken
  anything. It is not read-only. `clj_eval` is unchanged. See [docs/attach.md](docs/attach.md);
  the decisions are in [docs/nrepl-design.md](docs/nrepl-design.md) R0 and R0c.
- A minimal nREPL client in Babashka (`formwork.nrepl`); no new dependency, and no Java needed.
- The hooks record the harness process that runs each session. That lets an MCP server tell
  whether the session it was started for is still its harness's current one.

Three independent security reviews of attached evaluation found eight issues, then the
reviewers' reproductions, then three low ones. All are fixed with regression tests;
[docs/loop-security-review.md](docs/loop-security-review.md) lists them.

### Fixed

- formwork's MCP server no longer exits when a tool's input is nested so deeply that reading it
  exhausts the stack (some 100,000 levels). This also applies to `clj_eval`. The call fails
  instead, and the other tools stay available.

### Changed for existing users

- Nothing to do. Attached evaluation is off unless you switch it on. Without it, the hooks
  behave as in 0.4.1, at the same cost **[measured]**. The one exception: with the live loop
  off or never used, they now register sessions where attached evaluation is switched on or a
  process was ever attached.
- formwork-report is unchanged apart from its version string: projects can keep `v0.4.1`.
- No breaking changes.

### Known limitations

- **Experimental.** On macOS, identity checks and admission are tested automatically in CI,
  not in real interactive sessions. Windows is refused.
- **Claude Code and Pi only.** Qwen Code, and other MCP clients, are not offered the tool.
  Their MCP servers do not learn which session they serve, and a session id alone is not
  enough.
- **The same user's processes can get around it.** formwork is not a sandbox. A process of
  your user can connect to the nREPL port itself, edit formwork's files, or drive a terminal of
  its own, which passes the terminal checks. Admission in a terminal or in Pi's dialog is a
  safeguard against accidents and a confused model, not proof that a person decided.
- **Not read-only.** Code runs with the process's full rights. An interrupted evaluation may
  still be running, and revoking undoes nothing.
- **What depends on the process is decided there, form by form.** That covers aliases, tagged
  literals other than `#inst` and `#uuid`, and compiling. Such a later form fails after the
  forms before it ran. nREPL's reader turns a carriage return in the code into a newline.
- **Each session is admitted on its own.** There is no admission of future or resumed
  sessions. Pi's dialog works only in Pi's interactive mode.
- **The process must cooperate.** It reports through `formwork-report`, and serves nREPL on
  the loopback address with a `.nrepl-port` file.

## 0.4.1 — 2026-12-14

A maintenance release.

### Fixed

- **Stopping a command now also stops the processes it starts while being stopped.** formwork
  stops a test or REPL command when it times out, when the agent's harness ends formwork, and
  when the command is left running. Before, a process started between the listing of the
  command's processes and their end could keep running, adopted by init. This explains the macOS
  CI failure after the 0.4.0 tag. formwork now freezes the whole tree before ending it. On
  Linux it kills a process that would otherwise ignore or postpone SIGTERM. A small helper
  shell resumes the frozen processes even if formwork itself is killed half-way, so none stays
  stopped for good
  ([docs/DESIGN.md](docs/DESIGN.md#after-040-stopping-a-command-while-it-starts-processes-tested)).
  Stopping takes 6–90 ms (1 to 1,000 processes), against one listing before. Repeated runs on
  Linux and macOS found no leak; that does not prove that none can happen.
- The process-cleanup test now waits for the processes it checks, and watches only its own.

### Changed for existing users

- Nothing to do. formwork-report is unchanged apart from its version string: projects can keep
  `v0.4.0`.
- The stray `--help` file of the 0.4.0 tag is not in 0.4.1.

### Known limitations

- As in 0.4.0. A process that has already detached itself from the command's tree is not
  stopped. On macOS, a shell stopped while it blocks SIGTERM could still start one more process:
  formwork cannot read signal masks there, and this was not seen in 30 macOS stops.

## 0.4.0 — 2026-12-14

The live loop, Step 0, experimental ([docs/loop-design.md](docs/loop-design.md)): the first step
towards bringing coding agents into Clojure's live development loop. Where no process of a
project reports through `formwork-report`, formwork behaves as in 0.3.0 (the same hook output,
step by step), apart from one more hook per prompt (below). Live nREPL attachment is not part of
this release.

### Added

- **formwork-report** (`report/`): a library
  with no dependencies, for the JVM and Babashka, that a project's development tools call:
  - `load!` around their own load of a file, and `loaded!`/`failed!` for loaders that report
    afterwards; `batch`, `watching!`, `check!`;
  - `pointed!` and `show!` for the developer's pointers and shared values;
  - `sessions` lists the agent sessions working on the project.
  It writes bounded EDN lines, one file per process, to `~/.cache/formwork/loop/`
  ([docs/loop-protocol.md](docs/loop-protocol.md)). It never throws into the project or changes
  what the project's code does, and starts no thread. A project adds it to its development alias
  as a git dependency at formwork's release tag, `v0.4.0` (with the tag's SHA, which the Clojure
  CLI and Babashka require; [report/README.md](report/README.md)). It has no releases, registry
  or version of its own.
- **Load results next to the agent's edit.** When a process of the project watches the edited
  file, the edit's hook waits up to 2 s for the project's report. It says whether the agent's
  text loaded or failed (with the project's error), matched by content hash, never by time.
  "Loaded" means only that: not that the change works, that removed definitions are gone, or
  that a fresh process would load ([loop-design.md §4](docs/loop-design.md#4-states)).
- **Pointers and shared values with the developer's next message**:
  - Claude Code and Qwen Code receive them through a new `UserPromptSubmit` hook, Pi through
    `before_agent_start`;
  - each is delivered once, to one session, at most the latest 5;
  - with several sessions on a project, the project's tool chooses (`:to`). Without a choice
    none receives it, and the developer is told why.
- **A registry of agent sessions** (`~/.cache/formwork/loop/sessions/`), written by the hooks.
  It holds the harness, an optional label (`FORMWORK_SESSION_LABEL`; Pi's session name) and
  the last activity. A new `SessionEnd` hook (Pi: `session_shutdown`) marks the end.
- **Stop**: a failed load of the text the agent's edit tool wrote, in a running process that
  never loaded it, keeps the agent working once (`:loop {:stop :report}` or `:off` to change).
  A change found after a shell command is reported but never blocks: it may be the developer's.
- **Runtime identity.** A reporting process is identified by its process id and start time.
  One whose start time cannot be compared is *uncertain*: its reports are not used as evidence,
  never waited for, and never block. A reused process id cannot revive an old report.
- `formwork doctor` lists the reporting processes and the known sessions. New settings:
  `:loop` and `FORMWORK_LOOP*`. Hook options `--harness` and `--label`.
- **Examples** for conj-2026 and parens-to-production, with scripted end-to-end runs
  ([examples/loop](examples/loop/README.md)).

### Changed for existing users

- **One more formwork start per prompt** (the `UserPromptSubmit` hook, about 80 ms), and one at
  session end. Where the loop has been used on the machine, the prompt, start and stop hooks also
  note the session in the registry (about 20 ms more).
- **Copied hook settings** (Qwen Code's example settings, a hand-made Claude Code configuration)
  need the new `UserPromptSubmit` and `SessionEnd` entries and the `--harness` option for the
  loop. Without them everything else works as before.
- **Measured against v0.3.0** on identical projects, alternating: every existing hook within a
  few milliseconds (large project, warm session start 524 → 521 ms); the prompt hook 86–90 ms
  ([loop-design.md §12](docs/loop-design.md#12-overhead)).
- **Pi** passes the session id and the harness to every formwork call.

### Known limitations

- Experimental. Its capabilities are demonstrated, not shown to make agents more accurate or the
  developer faster; [docs/loop-research-plan.md](docs/loop-research-plan.md) plans how to
  measure that.
- The application and the agent's hooks must run as the same user and resolve the same state
  directory. On Windows the library writes nothing.
- Tested on Linux: automated tests, scripted runs in two real projects, and the interactive
  interfaces of Claude Code, Pi and Qwen Code with a local model. On macOS only the automated
  tests ran (CI); no harness was used there.
- Pointers are delivered at most once: one lost between formwork and the model (a hook killed
  after taking it, a harness dropping hook output) is gone, never repeated.
- A successful load is not evidence that the change works, that removed definitions are gone,
  or that a fresh process would load the project; leftover definitions are not detected.
- The decisions, open questions and limits are in
  [loop-design.md §16](docs/loop-design.md#16-decisions-and-limitations). The security and
  reliability review is in [docs/loop-security-review.md](docs/loop-security-review.md).

## 0.3.0 — 2026-12-13

A maintenance and integration release, from a field report on a production code base
([docs/DESIGN.md](docs/DESIGN.md) §7). No configuration changes are needed.

### Added

- **Monorepo roots.** A session started at the root of a repository whose Clojure projects are
  below it (no project file at the root) is taken on: in Claude Code, Qwen Code and Pi, edits,
  shell commands and stopping are checked there as in a project. One snapshot at the session's
  root covers every module below it, also when the root has a project file of its own: a
  module's findings from before the session are no longer reported as new. Each file is checked
  with its own module's configuration and clj-kondo cache, also after a shell command (the
  root's configuration was applied before). `formwork doctor` says `Status: active (monorepo
  root)`, and `formwork config --json` lists the `modules`. With automatic verification, the
  tests of each module with changes run, each with its own command, and are named from the root
  (`[lib] Tests were run …`).
- **Changes by other tools.** Claude Code and Qwen Code settings match tools of MCP servers
  (`mcp__.*`); formwork checks what changed on disk after them, as after a shell command. Pi runs
  the same check after every tool that is not known to only read (`read`, `grep`, `find`, `ls`),
  tools of other extensions included.
- **Pi: a counterpart of the Stop hook.** Before the agent stops for good (`agent_before_settle`),
  a changed file that does not read, or tests that automatic verification finds failing, are
  told to the agent, which continues once. Formatting at the finish now happens there too.
- **Pi passes the text before an edit** (`formwork after-edit FILE --before -`), so a change is
  judged against it also where formwork has no snapshot, and a repair is checked against lines
  the change did not touch.
- **Pi outside a project** checks the Clojure files the agent edits, as the hooks of other
  harnesses do. Before, the extension did nothing at all outside a project.

### Fixed

- **A repair no longer swallows lines the change left behind.** When an agent replaced the
  first line of a multi-line form with a complete new one and left the old continuation lines
  to delete next, the repair re-derived the closers from those stale lines: it reopened the new
  form and pulled them in. The result read, but meant something nobody wrote. Now, with the text
  before the change, a repair that would put lines the change did not touch inside a form the
  change wrote complete is not made. The note names those lines, the form, and the two ways out
  (delete them, or make the suggested change). Replayed on the research's judged repairs: 3 of
  11 wrong repairs refused, none of 113 right ones (`test/quality/repair_replay.clj`).
- **Nesting notes accept the project formatter's layout.** A disagreement between indentation
  and delimiters that the project's formatter itself produces is not reported: zprint indents
  an argument after a list head, and a binding value on the line after a destructuring map,
  further than the indentation rule allows. In a zprint project without the zprint library,
  nesting notes are off until `formwork setup` fetches it.

### Changed for existing users

Nothing needs to be done, except where Qwen Code settings were copied by hand.
- **Sessions at a monorepo root** are taken on where formwork did nothing before: the session
  start analyses each module (in the background above 300 files), and shell commands are
  followed by a check of what changed.
- **Pi** checks what changed on disk after every tool not known to only read: with nothing
  changed, about 90 ms on a 500-file project. Formatting at the finish (`{:format {:auto
  :finish}}`) moved from `agent_end` to `agent_before_settle`.
- **Qwen Code settings copied from `adapters/qwen-code/` before 0.3.0** do not match MCP tools.
  Copy the new `matcher` lines to have their changes checked. The Claude Code plugin and the Pi
  package update by themselves.
- **Overhead** (`test/perf/overhead.clj`, two runs each against 0.2.0 on one machine): an edit
  check takes about 10–15 ms more (the repair is checked against the text before the change),
  a large project's warm session start about 45 ms more (each module analysed into its own
  cache); shell commands, verification and doctor are unchanged within the noise.

### Known limitations

- **Tested with one local model**, in Claude Code 2.1.346, Qwen Code 0.29.9 and Pi 1.9.1, one
  run per harness and scenario ([docs/DESIGN.md](docs/DESIGN.md) §7). Stop and its Pi
  counterpart keeping an agent working, the refused repair and the text before an edit are
  covered by the tests, not by those runs.
- **Monorepo roots** are recognised inside a git repository with 1 to 20 projects at most four
  levels below; nested repositories are not looked into.
- **Platforms** as in 0.2.0: Linux, and the tests on macOS.

## 0.2.0 — 2026-12-12

The first public release of formwork as a standalone product: an early release, not a
declaration of API stability.

### Highlights

- **Standalone and MIT-licensed.** formwork has its own repository and history. The research it
  came from, with the research-era prototype (0.1.0), is at
  [mapidentity/formwork-research](https://github.com/mapidentity/formwork-research).
- **Babashka-native.** Babashka is the only requirement. Java and the Clojure CLI are needed
  only to run a JVM project's own tests and REPL.
- **Explicit dependency setup.** `formwork setup` is the only command that downloads (clj-kondo,
  and cljfmt or zprint). Nothing is installed silently, and no network is needed after setup.
- **Project-aware.** formwork discovers and uses the project's clj-kondo configuration, its
  formatter (cljfmt or zprint, with cljfmt as the fallback), its test command and its runtime.
  `formwork doctor` shows what it found; `.formwork.edn` and a user configuration override
  only how formwork integrates.
- **Automatic delimiter repair.** Closing delimiters are re-derived from indentation, only where
  unambiguous, and always reported with the changed lines.
- **Incremental, actionable diagnostics.** Only the clj-kondo findings a change introduced,
  using the filter the research measured (broken and suspicious; no style).
- **Missing string quotes are located.** formwork names where the quotes stop pairing up, not
  where the reader gave up: the right line in 51–83% of cases on three code bases, against
  9–21% for the reader's position. Regexes that do not compile are located too.
- **Execution safeguards.**
  - Deadlines, bounded printing and condensed reports.
  - JVM stall reports.
  - Whole process trees stopped at the deadline.
  - Output capped before it reaches the agent.
- **Project trust controls.** A repository's `.formwork.edn` cannot switch on automatic test
  runs until you run `formwork trust` for that content.
- **Pi and Claude Code.**
  - A Pi package with `/formwork` commands.
  - A Claude Code plugin and marketplace with `/formwork:doctor`, `/formwork:setup` and
    `/formwork:trust`.
  - Both run their own installation, never another `formwork` on the PATH.
- **Conservative defaults, as the research supports them.** Repair and diagnostics are on.
  Automatic verification, automatic formatting and agent tools are off.

### Reliability and security

- **State** is written atomically and locked per project. Damaged or unwritable state is
  ignored.
- **Safe writes.** A repair or formatted form is written only if the file still holds the text
  that was checked. Permissions are kept, and links stay links.
- **Project boundary.** formwork's own tools act only inside the repository (or project) they
  run in. Nested repositories and links out of the project are left alone.
- **No code from configuration.** Formatter configuration is read without code evaluation, and
  the JVM REPL server reads requests as data only.
- **Doctor** shows which installation is running, and names another `formwork` that comes first
  on the PATH.
- **Messages.** With a JDK but no Clojure CLI, formwork said "`clojure` was found"; it now says
  that no `clojure` was found (the same for Leiningen).

### Performance

- A hook outside a Clojure project returns in about 25 ms.
- In a 2,500-file project an edit check takes 0.17 s instead of 2.4 s, and a session start
  under 1 s instead of 36 s (the first analysis runs in the background).

### Breaking, compared with 0.1.0 and the research-era checkouts

- **The repository is new.** Installations made from `github.com/mapidentity/formwork` before
  2026-12-12 should be reinstalled, and the tag `v0.1.0` now lives in formwork-research
  ([docs/migration.md](docs/migration.md)).
- **The launcher** is `bin/formwork` at the repository root (it was `formwork/bin/formwork`).
- A project's `{:verify {:auto …}}` needs `formwork trust`.
- Exit status 3 means that formwork itself failed (it was 2, the usage-error status).
- Removed: `formwork replace-sexp`, the stdio mode of the REPL servers, and the old Pi
  extension.

### Known limitations

- **Platforms.** Tested on Linux: the tests locally and in CI, and Pi and Claude Code installed
  from GitHub. On macOS (Apple silicon) the unit and end-to-end tests pass in CI, but Pi and
  Claude Code have not been tried there. WSL is expected to behave as Linux but is untested.
  Native Windows is not supported.
- **Runners.** Leiningen and kaocha test runs are built but have not been run. ClojureScript
  gets repair, diagnostics and formatting, but tests only through the project's command.
- **Optional dependencies.** Diagnostics need clj-kondo, and formatting needs cljfmt or zprint
  (`formwork setup`). A JVM project's tests need a JDK and the Clojure CLI or Leiningen.
- **Automatic formatting** is available, but its effect on agents has not been measured.
- **Repair trusts indentation.** Missing quotes are located but never repaired.
- **The MCP server and the form tools** are experimental.
- **Pi and Claude Code** were tested at Pi 1.9.1 and Claude Code 2.1.346, with one local model.

## 0.1.0

The packaged research-era prototype, released from the combined research repository (now
[formwork-research](https://github.com/mapidentity/formwork-research), tag `v0.1.0`).
