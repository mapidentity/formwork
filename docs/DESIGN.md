# formwork: design of the project-first architecture

Status: implemented (2026-12-11); released as 0.2.0 (2026-12-12, §6), 0.3.0 (2026-12-13, §7) and 0.4.0 (2026-12-14, §8). This file records
the audits, the plans, and every decision with its reason. Paths such as `report/REPORT.md`,
`bench/…` and `formwork/test/harness/…` are in the research repository,
[formwork-research](https://github.com/mapidentity/formwork-research). Claims are marked: **[measured]** (in the research report, `report/REPORT.md`),
**[tested]** (by formwork's own tests or a scripted run), **[judgment]** (an engineering decision not
measured with a model), **[hypothesis]** (untested).

## 1. Audit: what existed before this refactor

| Capability | State before | Evidence | Action |
|---|---|---|---|
| Delimiter repair (closers from indentation, reported) | implemented, validated | 2,649 synthetic errors, 0 wrong; 159 of 173 agent repairs gave the intended structure **[measured]** | keep unchanged |
| Nesting note (indentation vs. delimiters) | implemented | part of every checks arm; not measured on its own | keep |
| Incremental clj-kondo diagnostics | implemented, validated as part of the checks arm | **[measured]** (with repair): −51% to −82% turns on unreadable files | modify: drop formwork's own lint policy (it raised two linters and filtered by its own type lists); use the project's configuration, cache and working directory; classify by clj-kondo's own levels |
| Change detection (snapshot, `after-command`) | implemented, used in all agent runs | **[measured]** indirectly | keep |
| Project root | nearest directory with a project file above the working directory | **[tested]** | modify: resolve the *module* root per file (monorepos) |
| Configuration discovery (linter, formatter, tasks, docs) | absent | — | new |
| Configuration precedence, `.formwork.edn`, user preferences | absent | — | new |
| Formatting | absent | — | new; off by default (§5) |
| Runtime: JVM (Clojure CLI) | implemented, validated | all agent experiments **[measured]** | keep; becomes one backend |
| Runtime: Babashka, none | added in this refactor | **[tested]** without Java | new |
| Runtime: Leiningen, ClojureScript | absent | — | new: verification through the project's commands |
| Test command | `clojure -M:test` only | — | modify: discover the project's command |
| Execution safeguards (stall/deadlock report, deadline, bounded printing, condensed reports) | JVM guard implemented | scripted hang scenarios **[tested]**; in agent runs | keep for the JVM; Babashka gets deadline + bounded printing (no stall detection: no thread CPU times in Babashka) |
| Automatic verification | implemented, on by default in the adapters | no measurable benefit over the checks alone; the selection rule chose the arm without it twice **[measured]** | make it **off by default** (the research-backed default) |
| Duplicate-verification avoidance (`verify --seen`) | implemented | used in agent runs | keep; extend to `bb test` and discovered commands |
| Hook adapter (Claude-Code-style) | implemented | Qwen Code: scripted + one model session; Claude Code: synthetic events only | keep; test in Claude Code for real |
| Pi extension | implemented | 8 runs with the model (E13) **[measured]**: works, no effect measurable at n = 8 | keep; tools off by default; locate the CLI relative to the package |
| MCP server | implemented | scripted protocol session | keep |
| Optional tools (`clj_eval`, `clj_test`, form tools) | implemented, on by default in Pi | form tools: no benefit; REPL: no pass-rate effect, −38% compute time on the larger project **[measured]** | off by default; opt-in |
| Installation | clone + symlink; optional uberjar | — | Babashka only; no build step; `formwork doctor` |

## 2. Plan (in the order of the brief)

All eight steps are done.

1. Babashka-native core: no Java for anything that does not run project code (runtime backends; clj-kondo from the PATH or Babashka's pod registry; `doctor`, `setup`).
2. Project discovery and configuration resolution: module roots, an inventory of the project's tooling, one precedence order, cached with invalidation.
3. Project-aware linting (the project's clj-kondo configuration, levels, cache) and formatting (cljfmt or zprint, the project's configuration, changed forms only).
4. Runtime-aware verification: the project's own test command, safeguards where they fit.
5. One core for every adapter: the adapters ask the CLI (`formwork config --json`, `formwork hook`); defaults from the research.
6. Installation: Pi package from Git, Claude Code plugin with a marketplace file, plain checkout; no build step.
7. Integration tests (`bb test:integration`) and real harness runs (`formwork/test/harness/` in formwork-research).
8. Documentation (README, this file, adapter notes).

## 3. Configuration precedence

1. Invocation overrides (command-line options, `FORMWORK_*` environment variables).
2. Project-local formwork configuration: `.formwork.edn` in the module root (or a parent up to the repository root).
3. The project's own tooling: `.clj-kondo/`, formatter files, `bb.edn` tasks, `deps.edn` aliases, `project.clj`, `Makefile`, `package.json`.
4. User preferences: `$XDG_CONFIG_HOME/formwork/config.edn` (default `~/.config/formwork/config.edn`).
5. Built-in defaults.

formwork configuration only controls integration behaviour (what runs automatically, which command
to use, which formatter to prefer). It never duplicates configuration owned by another tool: lint
rules stay in `.clj-kondo/`, formatting rules in the formatter's file. `formwork doctor` prints every
effective value with its source.

## 4. Decisions

### What the agent is told about lint findings

clj-kondo finds what the project's configuration says, and nothing else: formwork no longer
passes level overrides on the command line. (The research version raised `unused-value` and
`unresolved-var`, which overrode a project that had set them otherwise; with clj-kondo
2026.12.07 both are reported at `:warning` by default anyway.)

What is *pushed* to the agent after an edit is an integration decision and stays formwork's:
`:lint/report`, a set of kinds and levels. The default is `#{:broken :suspicious}`, the
classification the research measured (§2 of the brief asks to distinguish errors, warnings
and style; §10 to keep the measured configuration as the default). `:broken` means "will not
read, compile or run" or an error by the project's configuration. `#{:error :warning}` selects
by the project's levels instead.

- **[tested]** On 1,622 stored model solutions (every single-function experiment) the current
  default pushes exactly what the research version pushed: 440 findings, identical in type,
  position, message and label (`bench/scripts/lint_policy_compare.clj`). Not replayed: the
  per-change deltas of the agent runs with project context. The classification and the delta
  logic are unchanged, so no difference is expected there.
- **[tested]** `#{:error :warning}` would push 466 on the same corpus: 26 more in 25 solutions,
  all style (single-operand comparison 13, loop without recur 6, redundant let 5, two others).
- **[judgment]** An unresolved var is labelled `error` even where clj-kondo's level is
  `warning`: it fails at compile time. This keeps what the model saw in the research.

An intermediate version of this refactor pushed by level only. It was caught before release
by the research harness's own use of the older option name (`:tiers`, since removed), and the
measurement above.

### Defaults: repair and diagnostics on; verification, formatting and tools off

**[measured]** Repair with diagnostics is the one robust effect in the research (fewer turns on
unreadable files). Automatic verification added nothing measurable on top of it, and the
selection rule chose the arm without it on both task sets (report 7.1, 7.7). The REPL showed no
pass-rate effect (7.1, 7.7), the form tools no benefit (7.4). They stay available as opt-in settings.

### Formatting

**[judgment]** Not measured with a model, so off by default. The brief asks to investigate the
lifecycle. All four moments are implemented and selectable with `:format {:auto …}`:

| moment | risk | benefit |
|---|---|---|
| on request (`formwork format`) | none: the agent or the user decides | formatted code without surprise |
| after each edit (`:edit`) | the model's copy of the file goes stale: its next exact-text edit of those lines fails | the model sees canonical code at once |
| after the last edit of a turn (`:batch`) | the same, once per turn; tests then run on formatted code | fewer stale copies than `:edit` |
| when the agent finishes (`:finish`) | none for the agent; the user gets formatted code | nothing for the agent |

**[measured, related]** In the research, text the model has to reproduce exactly is a real
cost: whole-file context in front of a single edit was followed by five failed matches against
none (report 7.3). Reformatting lines the model has in context could plausibly cause the same.
That is why the `:edit` note says which lines changed and asks to re-read them.

**[hypothesis]** `:finish` costs the agent nothing and `:edit` costs turns. Experiment to
decide: the larger project's development tasks (as in 7.7), arms `checks` vs. `checks +
format :edit` vs. `checks + format :finish`, 8 runs per task. Measures: failed exact-text edits
per run, turns, passes, and whether the final diff is formatted. Until it has run, the default
stays off.

Safety of formatting **[tested]**: a formatted form is kept only if its token stream
(rewrite-clj nodes without whitespace, newlines and commas) equals the original's. Comparing
the read data was tried first and was unsound: regex literals never compare equal,
syntax-quote gensyms differ between reads, and reordered map keys compare equal. Forms that
appear verbatim in the session's baseline are not touched; nor are forms that do not start at
column 1.

### Downloads only in `formwork setup`

**[judgment]** §8 forbids installing dependencies automatically. clj-kondo and the formatter
libraries are formwork's own dependencies, not the project's, but a hook run reaching the
network unannounced is the same kind of surprise. `setup` is the only command that downloads
(clj-kondo through Babashka's pod registry, the formatter from Clojars). Everything else uses
what is installed, works without it, and `doctor` says what `setup` would add.

### Writing into the project

Nothing, with one exception **[judgment]**: when the project already has `.clj-kondo/.cache`,
clj-kondo's analysis cache goes there. Any clj-kondo run in the project (editor, clojure-lsp,
CI) does the same, and the cache knows the project's dependencies. Otherwise the cache lives in
formwork's state directory. Directories that are not Clojure projects get no state at all
**[tested]**.

### Runtimes

- **[judgment]** Babashka is never used for a JVM project, even when Java is missing: the same
  code can mean different things (interop, libraries, `*clojure-version*`). Without the project's
  runtime, `formwork test` says what is missing, and everything that does not run project code
  still works **[tested]**.
- **[tested]** Babashka has no thread CPU times (`java.lang.management` is absent), so the JVM
  guard's stall detection cannot be ported. Babashka runs get the deadline and bounded printing
  only. Babashka's built-in test reporter ignores `*print-length*` bound in interpreted code, so
  the guard renders values with limits itself before reporting (an infinite sequence in a
  failing assertion otherwise ran out of memory after 88 s).

### Which test command

Order: `.formwork.edn`; `bb.edn` task `test`; `Makefile` target `test`; `deps.edn` alias `:test`;
`lein test` (a `project.clj` with `defproject`); `package.json` script `test`. **[judgment]**:
a task or target the project wrote is the project's own statement of how to test, and often
wraps the alias with setup. The cost is that formwork's guard reaches only `bb …` commands
(`--init`) and `clojure -M:test` (`-Sdeps`, `-i`). A Makefile target that calls the Clojure CLI
gets the deadline but not the JVM guard. The project's command is still preferred, because a
guarded alias that skips the project's own setup would test something else.

### Module roots

A file belongs to the nearest directory above it with `deps.edn`, `bb.edn`, `shadow-cljs.edn`
or a `project.clj` containing `(defproject`. **[tested]**: the last condition exists because
formwork's own `src/formwork/project.clj` was taken for a Leiningen file.

### Adapters

The Pi extension and the Claude Code plugin hold no settings of their own. The Pi extension
reads `formwork config --json` at start and again at every prompt, and the hooks resolve the
configuration on every call.
Both are inert outside Clojure projects **[tested in both harnesses]**. Testing them in the
real harnesses found two defects the synthetic tests had missed (sets in `.formwork.edn`, state
written for non-Clojure directories).

## 5. Validation

| what | how | result |
|---|---|---|
| unit tests | `bb test` | 22 tests, 195 assertions, 0 failures |
| integration (§10 list) | `bb test:integration`: temporary projects, the real launcher, no Java on the PATH (one JVM test with Java; Leiningen, kaocha and the Cognitect runner through stand-in executables that record the command) | 23 tests, 116 assertions, 0 failures |
| Pi 1.9.1 | `formwork/test/harness/pi_harness.clj`: `pi install` from a local package, sandbox user, local model | diagnostics, opt-in verification, opt-in `clj_eval`, silence outside Clojure projects |
| Claude Code 2.1.346 | `formwork/test/harness/cc_harness.clj`: plugin from a local marketplace, sandbox user, local model, no account | diagnostics as `PostToolUse` context, verification as `PostToolBatch` context, silence outside Clojure projects |
| research baseline | `bench/scripts/lint_policy_compare.clj` | identical pushed findings on 1,622 solutions |

Not covered: installation from GitHub (the repository was not published when this was
written; the local-path forms of the same commands were run); real Leiningen and kaocha runs
(neither is installed here: the commands formwork builds are checked, not their execution);
ClojureScript beyond running a discovered command; Windows.

The numbers in this table are those of 2026-12-11; §6 has the release's.

## 6. Release preparation (0.2.0)

The brief: a reliable, lightweight, independently distributable product, without new scope and
without weakening what the research measured. Prefer simplification; change working parts only
for a concrete reason.

### Audit and what was done

| area | found | done |
|---|---|---|
| repository | product and research in one tree: an install was 215 MB on disk (24 MB of history, 3,262 result files) to get 0.5 MB of product | two repositories: this one (product only, new history from 0.2.0) and formwork-research (the old repository, renamed, history unchanged) |
| leftovers of the research | old Pi extension, stdio REPL mode, `replace-sexp`, unused functions, the `:tiers`/`:levels` aliases | removed **[tested]**: nothing used them |
| JVM REPL server | requests read with `read-string`: `#=(…)` ran before the token check | `edn/read-string`; socket timeouts **[tested]** |
| launcher | bash, `readlink -f` (not on macOS) | POSIX `sh`; portable link resolution; without Babashka it says so once per session in a Clojure project, never blocks a hook **[tested]** |
| state | plain `spit`, no locking: parallel tool calls could lose each other's updates; a cut-off write left unreadable state | atomic writes (temporary file, atomic move), one lock per project, unreadable state treated as absent; unwritable state: formwork works without it **[tested]** |
| writes into the project | a repair overwrote the file even when it had changed since it was read; links were replaced by files; permissions reset | compare-and-write; links followed, permissions kept **[tested]** |
| project boundary | the form tools and `outline` acted on any path the model gave | only inside the repository (or project) they run in **[tested]** |
| nested repositories, generated trees | scanned (a vendored checkout's changes were reported) | a directory with its own `.git` is another project; `node_modules`, `target`, caches skipped **[tested]** |
| processes | test commands could outlive a timeout (grandchildren), and their output was unbounded | process trees stopped on timeout and when formwork itself is stopped; output capped at 2,000,000 characters before parsing **[tested]** |
| trust | a cloned repository's `.formwork.edn` could switch on automatic test runs, executing its own commands from hooks without any prompt | needs `formwork trust` for that file content; the user can switch it on directly **[tested]** |
| formatter configuration | `.cljfmt.clj` is read with the Clojure reader: `#=(…)` ran inside formwork | read with `*read-eval*` off; zprint's options are data and refuse functions **[tested]** |
| diagnostics for a missing quote | the reader's position, often the end of the file, with a misleading message | located (below) |
| overhead | a large project's session start took 36 s; every hook re-hashed every file | below |
| discoverability | `setup`/`doctor` only on the command line; Pi users could not reach the CLI easily | `/formwork …` in Pi; `/formwork:doctor`, `:setup`, `:trust` in Claude Code; `formwork` on the agent's PATH there; one notice per project about what is missing |

### Missing quotes **[measured]**

A missing (or extra) `"` flips the pairing of every later quote: code reads as string and string
as code until the reader stops, usually far below. formwork now looks for the point where the
string tokens (from its own lexer) change from prose to code and the gaps between them from code
to prose. With an odd number of quotes it takes the best such point; with an even number (a later
quote swallowed by a `;` comment) only one that is clearly better than "nothing flipped".

`test/quality/runaway_strings.clj` removes each quote of each string literal in turn and checks
where formwork points. Right line (within two lines):

| code base | reader's position | formwork |
|---|---|---|
| formwork's sources (used to design the rule) | 21 % (36 %) | 51 % (66 %) |
| clj-kondo's sources | 16 % (22 %) | 66 % (78 %) |
| babashka.nrepl's sources | 9 % (16 %) | 83 % (93 %) |

The other side: 10,408 files with one delimiter removed instead; none was put down to a quote,
so the delimiter repair is never blocked by this. formwork's own sources are the hardest case:
their strings are full of code fragments and quotes.

Repair still refuses: balancing delimiters around a misplaced quote would hide the mistake.

### Overhead **[tested]**

`test/perf/overhead.clj`, every operation as the separate process a hook starts, milliseconds,
cold / warm (median of 5); the large project also has 20,000 files in `node_modules` and 5,000
in `.git`:

| | small (5 files) | medium (147) | large (2,499) |
|---|---:|---:|---:|
| session start, before | 173 / 165 | 1,265 / 1,266 | 36,152 / 35,968 |
| session start, now | 149 / 83 | 1,032 / 107 | 958 / 453 |
| shell command, nothing changed: before → now | 78 → 82 | 162 → 81 | 1,799 → 109 |
| shell command, one file changed | 144 → 155 | 327 → 175 | 3,455 → 201 |
| edit, valid code | 148 → 171 | 278 → 158 | 2,397 → 174 |
| edit, repaired | 142 → 174 | 266 → 172 | 2,376 → 173 |

Babashka itself starts in 16 ms; a hook outside a Clojure project (or for a file that is not
Clojure) now returns in 24 ms, because `formwork.main` answers it before loading anything else.
What made the difference: the snapshot keeps file stamps and content hashes instead of
re-reading every file; clj-kondo's analysis of a large project runs in batches, in parallel, and
in the background on the first session (above 300 files); the snapshot is no longer one large
EDN value rewritten on every check. No daemon: the measurements do not call for one.

### Repositories

**[judgment]** The product repository holds what is needed to install, run, understand and
maintain formwork. The research (benchmarks, harness runs, results, report) stays reproducible
in its own repository.

On 2026-12-12 the old repository was renamed `formwork-research`, keeping every commit id and
`v0.1.0`. This repository was created new, with a product-only history. Three options had been
weighed: a fast-forward, the rename with a new repository, and a force-push of a filtered
history. Before the decision, each was tested on a local git server: existing Pi and Claude
Code installs follow both a fast-forward and a new history at the same URL. A fresh clone is
22 MB with the research history and a few hundred KB without it. The release preparation
commits are kept in formwork-research, branch `product-preparation`. User steps:
[migration.md](migration.md).

### Release testing

What each result rests on:
- **local**: this machine (Linux x86-64);
- **CI**: GitHub Actions (`.github/workflows/test.yml`), no model;
- **synthetic harness**: the harness's extension API driven by a stand-in, no model;
- **real harness**: Pi or Claude Code itself, installed from GitHub by a new unprivileged user
  whose home path has a space, with a `PATH` without Java, the Clojure CLI or clj-kondo;
- **real model**: a real harness with one local model (Qwen4-35B-A3B).

| what | kind | result |
|---|---|---|
| unit tests, `bb test` | local; CI on Linux x86-64 and macOS (Apple silicon) | 27 tests, 231 assertions, 0 failures on each |
| end-to-end, `bb test:integration` | local; CI on Linux and macOS | 42 tests, 200 assertions, 0 failures on each; the JVM test (JDK and Clojure CLI) ran on each |
| Pi extension, `bb test:pi` | synthetic harness: local; CI (Linux, Pi 1.9.1) | 6 scenarios pass |
| static analysis | local; CI | clj-kondo: 0 errors, 0 warnings |
| no research files needed | local: a new user, a copy of the repository, an empty `~/.m2` | the runner stops and names `bb test:setup`; after it, every suite passes |
| plugin manifests | real harness: `claude plugin validate .` on a fresh clone | passes (note: claude.ai would refuse a plugin with files in `bin/`) |
| Pi 1.9.1 | real harness | install, project install (`-l`, active only in that project), `pi -e` from a clone, `pi update --extensions` (moved ff31176 → 7e6ed54), remove (a project install needs `--approve` in print mode), reinstall, `@v0.2.0` |
| Pi, research-era install | real harness | a checkout of the old history at the new URL: `pi update --extensions` moves it (the old 24 MB history stays); remove and install gives a clean checkout. `@v0.1.0` fails against the new repository with git's own error and leaves nothing behind; `formwork-research@v0.1.0` installs |
| Claude Code 2.1.346 | real harness | marketplace add, install (user; project scope: enabled only in that project), update with nothing new, uninstall, marketplace remove and add, `#v0.2.0` |
| Claude Code, research-era install | real harness | plugin 0.1.0 from a marketplace pointed at the new repository: `marketplace update` re-clones it, `plugin update` goes 0.1.0 → 0.2.0; the documented uninstall and reinstall also works; the 0.1.0 copy stays in the cache either way |
| setup without Java, then offline | real harness | `formwork setup` fetched clj-kondo (pod registry) and cljfmt (Clojars). Then an edit hook, `format`, `doctor` and `test` made no network connection (strace: no `connect()` to an internet address). A deps.edn project says what is missing; repair and diagnostics still work |
| which `formwork` runs | real harness, real model | with a research-era `formwork` first on the agent's PATH, `/formwork:doctor` names it as another installation; a wrapper around it logged no call during 4 hooks, which ran the plugin's own copy |
| default feedback | real model | Pi and Claude Code: a written file with a missing `)` was repaired and the note reached the model. A new clj-kondo error was reported (hook run directly). Outside a project: no output, no state |
| commands | real model | Pi: `/formwork`, `/formwork version` (answered without a model turn); Claude Code: `/formwork:setup`, `/formwork:doctor`, `/formwork:trust` |
| optional capabilities | real model, and the CLI as the Pi user | `{:verify {:auto :batch}}`: ignored until `formwork trust`, then tests ran at the end of the batch (Claude Code: `PostToolBatch` context), untrusted again after the file changed; `{:format {:auto :edit}}` (Claude Code): the written form was formatted and the model told so; `FORMWORK_TOOLS=eval,test` (Pi): the model used `clj_eval` and `clj_test` |
| command line | real harness | clone and link: `doctor` reports "this installation"; `formwork mcp`: initialize, 6 tools listed |
| secrets and private data | the product tree and every blob of every commit | none found |

Install footprint, apparent size on disk (measured with clean installs):

| | research-era (0.1.0) | 0.2.0 |
|---|---:|---:|
| Pi checkout | 214.7 MB (24.0 MB history) | 0.7 MB |
| Claude Code marketplace clone | 214.2 MB | 0.7 MB |
| Claude Code plugin copy, per version | 190.8 MB | 0.5 MB |
| added by `formwork setup` (both) | clj-kondo 54.0 MB, cljfmt and its dependencies 5.1 MB | the same |

Found by these runs and fixed: a session that started with a broken file made `formwork format`
fail; `formwork check` used its own lint settings; a failure inside formwork could exit with the
"usage" status (all three on a local git server before the move to GitHub). CI on GitHub found
that the formatting tests relied on libraries already fetched on the test machine (now
`bb test:setup`), and that with a JDK but no Clojure CLI formwork said "`clojure` was found".

Still not covered:
- Pi and Claude Code on macOS;
- WSL and Windows;
- real Leiningen and kaocha runs;
- Babashka versions before 1.13.231;
- models other than the one local model.

## 7. After 0.2.0

### A field report

One team ran 0.2.0's Pi adapter in a production code base: zprint-formatted, a JVM project with
Datomic, a local Qwen model, seven tasks, one run each, against their own Clojure tools and
against neither. All three setups passed 7 of 7. With formwork the worker saw 1 reader error
(11 and 21 in the other setups) and checked brackets by hand 3 times (5 and 22); time did not
differ beyond the spread between runs. What formwork said: 7 new clj-kondo findings, all real;
12 repairs, one wrong; 2 nesting notes, both on code zprint had laid out. **[measured, by that
team]** The wrong repair cost more than its turns: the worker undid it, then made its edits to
that file with Python in bash for the rest of the task.

### Repairs that swallow lines the change did not touch **[measured]**

The wrong repair: the worker replaced the first line of a multi-line binding with a complete new
one and left the old continuation lines behind a comment, to delete them next. Inference from
their (stale) indentation removed the `)` of the new line, so they became its arguments.

The rule: with the text before the change, lines the change did not touch are found (common
first and last lines, then a longest common subsequence of the lines between, up to 250,000 line
pairs). A repair is refused when it would put such a line inside a form the change wrote
complete, opened and closed in one run of changed lines, unless the line was inside a form with
the same head and name before (`(let [y 1]` rewritten as `(let [y 2])` keeps its body).
Removing a wrapping form, adding one, and miscounted closers on changed lines are repaired as
before.

The research had replayed broader refusal rules (the edit took away more openers than closers;
it deleted a line that opens a form) and rejected them: the narrowest refused 10 right repairs
to catch 4 wrong ones. This one, replayed with `test/quality/repair_replay.clj` on the same 125
judged repairs after exact-text edits (one turn cannot be rebuilt): **3 of 11 wrong repairs
refused, 0 of 113 right ones**, plus the field report's case. The three are new tests or
`testing` forms written complete over the first line of an old one. Cost: matching the lines
takes about 100 ms at the limit, only when a repair is about to be made. Without a text before
(a new file, no snapshot) nothing changes.

### Nesting notes and the project's formatter **[tested]**

The note rests on parinfer's rule: a line indented right of an opener is inside that form. zprint
breaks it on purpose in two common layouts: the argument after a list head (`((fn …)` then the
argument two places in) and a binding value on the line after a long destructuring map. Both
reproduce with zprint's default settings. A note is now dropped when the project's formatter,
laying out the same top-level form, produces the same disagreement; two real nesting mistakes
are still reported (`check_test.clj`). zprint loads in about 130 ms in Babashka, paid only when a
note would otherwise be shown. Without the zprint library a zprint project gets no nesting notes:
formwork could not tell its layouts from mistakes.

### Monorepo roots, other tools, and stopping in Pi **[tested]**

The report's session started at a monorepo root: no project file there, Clojure projects below.
The Pi adapter decided once, from that directory, that it was not in a Clojure project and did
nothing. The Claude Code hook checked edits but no shell commands there, and reported a module's
old clj-kondo findings as new, because only the module could hold a snapshot and none was taken.
The same happened below a root that has a project file of its own: the snapshot covered the
files, but `after-edit` looked for one in the module.

- **One session root.** The snapshot is kept where the session starts: the project there, or a
  monorepo root, taken on when it is inside a git repository and has 1 to 20 projects at most four
  levels below it, nested repositories not looked into. The search stops past the limit. In a
  3,000-file repository without Clojure projects the session-start hook still returns in 61 ms
  and writes nothing. The session start marks such a root; a snapshot alone does not, because
  checking a Clojure file edited outside any project takes one of the file's directory, and
  that must not turn a home directory into a place where every shell command is followed by a
  scan. `after-edit`, `after-command` and the form tools record what they check
  there.
- **The module decides how.** A file is checked with its own module's configuration, clj-kondo
  configuration and cache; session start analyses each module into its own cache. Before, a shell
  command's changes were checked with the root's configuration.
- **Other tools.** Claude Code and Qwen Code both name MCP tools `mcp__<server>__<tool>`; the
  example settings now match them, and formwork treats them as commands (what changed on disk),
  because a path among their arguments may be one they only read. Pi runs `after-command`
  after every tool except `read`, `grep`, `find`, `ls` and its own read-only tools; with nothing
  changed that costs about 90 ms on a 500-file project.
- **Stopping in Pi.** Pi 1.9.1's `agent_before_settle` comes after retries and queued messages and
  can append a message and ask for one more run. The adapter sends it the Stop hook's event, with
  `stop_hook_active` set while it is continuing because of it, so the agent continues once and the
  next stop in a row is let through; `agent_settled` resets that. Formatting at the finish moved
  there from `agent_end`, which is not the end when Pi retries.
- **The text before an edit.** Pi reads the file at `tool_call` and passes it to `after-edit`
  (`--before -`), so a change is judged against it where there is no snapshot, and the swallow
  check above has its before-text.
- **Outside a project** the Pi adapter now checks the Clojure files the agent edits, as the hooks
  do; nothing else runs there.

Tested: `monorepo-root-without-a-project-file`, `monorepo-root-with-a-project-file`,
`monorepo-root-verifies-its-modules` and `what-is-not-a-monorepo-root` (integration), and the Pi
scenarios `other-tools-and-stopping`, `monorepo-root` and `outside-a-project`.

**With a model (2026-12-13).** Claude Code 2.1.346, Qwen Code 0.29.9 and Pi 1.9.1, each driving
the research's local model (Qwen4-35B-A3B, UD-Q3_K_XL; Claude Code through an
Anthropic-compatible endpoint), as an unprivileged user, Babashka 1.13.231, clj-kondo
v2026.12.07. The fixture: a git repository with two projects below a root without a project file,
`app` (Clojure CLI, an old unused-binding warning) and `lib` (Babashka, a test that `average`
returns 0 for no numbers). One run per harness and scenario: these check behaviour, they measure
nothing.

| | Claude Code | Qwen Code | Pi |
|---|---|---|---|
| at the monorepo root, `FORMWORK_VERIFY=batch`, the agent writes `average` without the empty case | the first run found a bug: no tests ran (fixed, below); then `[lib] … 1 error` with the failing assertion after the batch, the agent fixed it, all pass, Stop silent | the same report, appended to the edit's result | the same report, after the edit |
| an edit in `app` | `app`'s old warning not reported as new | | |
| a tool of another kind writes a broken file: an MCP server's (Claude Code, Qwen Code), another extension's (Pi) | the delimiter repaired and the new warning, on the MCP tool's result; the agent fixed the warning | the same; the tool came through Qwen Code's `tool_call` wrapper, and the hook was given the MCP tool's own name | the same, with "(The command ran before this fix …)" |
| outside a project (Pi) | | | the new warning on the edit |

The bug: the hooks pass the session's root as `--project`, which `verify` took to mean "only this
project"; a monorepo root has no tests of its own, so automatic verification never ran there
(`formwork verify` typed at the root worked). The hooks now verify the root's modules that
changed; `--project` typed by hand still names one project.

In Qwen Code and Pi the agent kept the one-line `average` the prompt asked for and said that the
test fails; Stop and its Pi counterpart did not repeat it, by design: what the agent was told
after its last change is not told again. Their blocking path is covered by the tests above, not
by these runs, as are the repair refusal and the text before an edit.

### Release testing (0.3.0) **[tested]**

Released on 2026-12-13 (tag `v0.3.0` = 3241be2). CI passed on Linux, macOS and the Pi job. From
GitHub, each as a new unprivileged user:
- **Pi 1.9.1:** an install put back at 0.2.0 moved to 0.3.0 with `pi update --extensions`, and a
  pinned install `@v0.3.0`.
- **Claude Code 2.1.346:** a 0.2.0 plugin moved to 0.3.0 with `claude plugin marketplace update`
  and `claude plugin update`, and a pinned marketplace `#v0.3.0`.
- **The command line:** a clone pinned at `v0.2.0`, then pulled.

`formwork doctor` named each installation as 0.3.0. One session per harness with the installed
copy and the local model: in Claude Code, verification ran at the monorepo root of the fixture
above; in Pi, a change made with `bash` was followed by its new clj-kondo warning, and the
module's old warning was not reported as new.

Overhead (`test/perf/overhead.clj`, two runs each against 0.2.0 on one machine): an edit check
takes about 10–15 ms more, the cost of checking a repair against the text before the change; a
large project's warm session start about 45 ms more, with each module analysed into its own
cache; the rest is unchanged within the noise.

### Two setups, optimized apart **[judgment]**

formwork serves two setups that want different things. Mixing them made the question of
automatic reloading go back and forth in the review of nrepl-design.md: the evidence for it came
from one setup, the reasons against it from the other. They are now optimized, measured and
documented apart.

| | the worker | the development flow |
|---|---|---|
| who | a model doing a task alone, such as the local Qwen of the research and of the field report | a person and the agent or agents they work with |
| environment | one nobody else works in while it runs: a checkout, the managed REPL formwork starts | the person's, while they work in it: their REPL, watcher, editor and running application |
| loading changed code | formwork's managed REPL reloads it (its measured use: nrepl-design.md, Appendix B) | the project's own tools; formwork never loads |
| goal | correct code in fewer turns and tokens, fewer unreadable files | a shorter cycle from what the person wants to a change that works in their running application, without breaking what they are doing |
| measured by | tasks with hidden tests; field reports | real runs on real projects (conj-2026, loop-design.md §14); field reports; the experiments of loop-research-plan.md |
| open work | what small models still get wrong after the 0.3.0 changes above | after Step 0 (0.4.0: load reports, pointing, choosing a session): attaching to the developer's REPL with explicit authorization (nrepl-design.md) |

Both use the checks after each edit (repair, clj-kondo findings, nesting notes, formatting),
verification, configuration and trust; a change there is checked against both. When an agent in
the flow hands a task to a worker, the worker stays a worker: it works in its own environment and
returns a change (nrepl-design.md, Open decision 17).

### Open from the same report

- A REPL that is the project's running process (nREPL), not a second one formwork starts. A design
  for the development flow is proposed for review in [nrepl-design.md](nrepl-design.md)
  (2026-12-13, revised after review; not implemented). It narrows the first idea noted here.
  formwork never loads project files into the developer's REPL: that is the job of the
  project's own tools.
- **Step 0 of the live loop, built without any connection** (0.4.0, experimental): [loop-design.md](loop-design.md), wire format in
  [loop-protocol.md](loop-protocol.md), security and reliability review in
  [loop-security-review.md](loop-security-review.md). An optional development library, `formwork-report`
  (`report/`), lets the project's loader report which text of a file it loaded, by content hash,
  and whether it failed. formwork's hooks match that to the agent's own edits and say "loaded"
  or "failed to load: …" next to the edit, and keep the agent working once at Stop while its own
  text fails to load. The same library lets the developer point at code or share a value from
  the running application, attached to their next message, once, to one session: the one the
  developer chose in the project's own tool when several work on the project (a small registry
  of sessions; with several and no choice, none). With no reporting process nothing changes but
  one hook per prompt (measured: loop-design.md §12). Tested in Claude Code, Pi and Qwen Code, on conj-2026 and
  parens-to-production with their own inspectors in a real browser, and with two real agents at
  once (loop-design.md §13, §14); a successful load is evidence of loading, not of correctness
  (loop-design.md §4). Its value is not measured, and the experiments to measure it are planned
  in [loop-research-plan.md](loop-research-plan.md). Where this can lead:
  [loop-vision.md](loop-vision.md).

## 8. 0.4.0

### Release testing (0.4.0) **[tested]**

Released on 2026-12-14 (tag `v0.4.0` = f501162). CI found two defects in the release candidate
(485bba3) before the tag. On Linux, a repaired edit that the project loaded before the hook
recorded it was never credited (loop-security-review.md, M1; fixed in b6fc87a). On macOS, a test
compared two spellings of the temporary directory (fixed in 22bdf4f). Two later Ubuntu runs
stopped while downloading the formatter libraries, before any test ran; each try took about 30
seconds, and the job log, which would show why, needs a GitHub login. The step now tries three
times and shows its output as an annotation. At the tag, Linux, macOS and the Pi job passed:
unit tests 66 / 445 assertions, end to end 53 / 272, the reporting library 16 / 84 in Babashka
and on the JVM, and every git-dependency check.

After the tag, one macOS run (02caa4e, a commit that changed only docs and the example patches)
failed `test-runs-leave-no-processes`: 500 ms after formwork was sent SIGTERM, the test command's
background child (`sleep 3013`) was still listed. The code that stops a command's processes
(`proc.clj`) was unchanged since 0.3.0, and the test passed in every other run on both
platforms, including the tag's and the next commit's. It was a real defect, which the test's
timing exposed: see the next section.

From GitHub, each as a new unprivileged user:
- **Pi 1.9.1:** pinned `@v0.4.0`; an unpinned install put back at `v0.3.0` moved to 0.4.0 with
  `pi update --extensions`.
- **Claude Code 2.1.346:** a pinned marketplace `#v0.4.0`; a 0.3.0 plugin moved to 0.4.0 with
  `claude plugin marketplace update formwork` and `claude plugin update formwork@formwork`.
- **The command line:** a clone at `v0.3.0` updated with `git pull`, then pinned with
  `git checkout v0.4.0`; `formwork setup` fetched cljfmt.
- **formwork-report:** `:git/tag "v0.4.0" :git/sha "f501162" :deps/root "report"` resolved in a
  deps.edn project with the Clojure CLI and in a bb.edn project with no Java on the `PATH`: one
  classpath entry, `report/src`; formwork's own code absent; nothing without the `:dev` alias.
  After the cache, Babashka made no network connection; the Clojure CLI, resolving afresh, tried
  a `git fetch` and, with git's network cut off, resolved from the cache.
- **The examples:** both patches, as published on main, applied to conj-2026 78d75fc and
  parens-to-production 409213d and resolved the library from GitHub; conj-2026 started with it,
  and `formwork doctor` listed its watcher.

`formwork doctor` named each installation as 0.4.0. One interactive session per harness used the
GitHub installation and the local model, on conj-2026 with the application running. In Claude
Code and in Pi, the agent's edit to a view was followed by "loaded src/demo/ui/views.clj as you
left it". The broader interactive runs (loop-design.md §14, run 11, in Claude Code, Pi and Qwen
Code) used the release candidate 67e32ca, before the M1 fix. That fix was exercised in real
sessions after the tag (below). Overhead against 0.3.0: loop-design.md §12.

The repository audit after the tag (all history: no keys, e-mail addresses or private names; the
only local paths are `/home/me/…` samples in the docs) found one stray file in the tag: `--help`
at the top, a measurement script's output committed by mistake. It is removed on main
(6625352) and named in the release notes; the tag is not moved.

### After 0.4.0: stopping a command while it starts processes **[tested]**

The macOS failure had two parts.

- **The test** waited until a process whose command line contained `sleep 3014` ran. The shell
  `sh -c "sleep 3013 & sleep 3014"` matched at once, before it had started either sleep, so
  formwork could be stopped while the shell was still starting `sleep 3013`. The test now waits
  until both sleeps run. It also watches only its own processes: its old cleanup and checks
  matched any process mentioning the marker, another shell's included (1371ca4).
- **The stop** was babashka.process's `destroy-tree`. It lists the descendants, then sends
  SIGTERM to the root and to each process listed. A process that a member of the tree starts
  between the listing and its own end is not in the list. When its parent ends, init adopts it
  and it keeps running. **[measured, Linux]** 0.4.0's code, stopping a command that starts a
  child every few hundred microseconds:
  - through formwork, 4 of 4 stops left 1–4 processes;
  - with `destroy-tree` alone, 5 of 6 stops did.

  3.5 s later the leftover processes still ran, with parent pid 1. So it was not a zombie, not a
  slow exit, and not a pid taken for another process: they were never signalled. The macOS
  failure fits this pattern: the process left was the one the shell starts in the background.
  On Linux the 0.4.0 test itself never failed: 0 of 40 runs under 48 busy processes on 24 CPUs.
  Load widens the window but does not cause the leak.

**The fix** (d7704db, a8bf381, and the guardian below) stops the tree before ending it:
1. SIGSTOP to the root. formwork waits until it is stopped.
2. It lists the descendants and stops each new one, until a listing finds none: a stopped
   process starts nothing. This phase is bounded by 2 s.
3. SIGTERM to each process found (through `ProcessHandle`, which checks the process's start
   time), then SIGCONT to all, so that they act on it.

Load revealed one more case. dash blocks all signals while it forks (strace:
`rt_sigprocmask(SIG_BLOCK, ~[])` before `clone`). A shell stopped inside that window keeps
SIGTERM pending; once continued, it finishes the fork and only then ends. That one child was
started after the last listing: it survived in 1–6 of 16–40 loaded stops. On Linux formwork
therefore reads each process's signal masks in `/proc` and sends SIGKILL to a process that
blocks or ignores SIGTERM. macOS's `ps` cannot show the masks (`ps: sigignore: keyword not
found`), so there every process gets SIGTERM.

| run | 0.4.0's stop | the fix |
|---|---|---|
| Linux (24 CPUs), the new test (two stops of a command that keeps starting processes), 36 busy processes | failed 8 of 8 runs | passed 12 of 12; after a8bf381, 8 of 8 |
| Linux, 40 stops of such a command under load, each checked for any survivor | | 0 of 40 left a process |
| GitHub `ubuntu-latest`, 15 runs of both tests (30 stops of such a command) | at least 10 stops left 1–5 processes | 15 of 15 runs passed |
| GitHub `macos-latest`, the same | at least 8 stops left 1 process | 15 of 15 runs passed |

The GitHub runs come from a temporary workflow on a branch since deleted; the annotation that
carries their output is cut at 4,096 characters, hence "at least". These runs make leaks of this
kind much less likely; they do not show that none can happen.

**The review before the release** (2026-12-14) went through the cases below. It found one defect,
introduced by the fix: a formwork killed while it held the tree frozen left it frozen for good.
A process that handles SIGTERM, a JVM or a shell with a trap, waits for the SIGCONT that formwork
was about to send. That took a harness sending SIGKILL a few milliseconds after SIGTERM: in 24
runs with SIGKILL 0 to 55 ms after SIGTERM, 4 left processes stopped, all at 0 or 5 ms
**[tested]**; with 0.4.0's code, none did. Now the stops go through a *guardian*: a small shell
that formwork starts for each stop. It stops the processes formwork names on its input and, when
that input ends, continues all of them. The input ends when formwork is done, when it fails, and
when it is killed, since the pipe closes with it. The guardian ignores SIGHUP, SIGINT, SIGTERM
and SIGPIPE. After this change, 0 of 48 such runs left anything stopped. The 8 runs killed within
5 ms left the processes running, because formwork died before it could end them, as when it is
killed before any stop. `formwork-killed-while-stopping-leaves-nothing-frozen` pauses formwork
once the tree is frozen, kills it then, and fails when the guardian does not continue the tree.

| case | what happens |
|---|---|
| a process started while the tree is being stopped | frozen with the rest: listing repeats until nothing new appears. A process started after the last listing by a shutdown handler (a JVM shutdown hook, a shell's trap) is not stopped |
| a process that ignores or blocks SIGTERM | Linux: SIGKILL, so it runs no shutdown handler. macOS: SIGTERM only, as in 0.4.0, so a process that ignores it keeps running |
| a process that does not stop | the freeze waits 2 s at most (a process in uninterruptible sleep stops only when it leaves it), then ends what it found |
| a process that ends while it is examined | every read of `/proc` or `ps` is guarded, and ended processes are skipped |
| a reused process id | SIGTERM and SIGKILL go through `ProcessHandle`, which checks the start time. SIGSTOP and SIGCONT are sent by number: a process that ended and whose id was reused within the milliseconds between a listing and the signal would be stopped and continued, not ended. Not observed |
| a signal that cannot be sent | `kill` goes on with the other ids. If no guardian can be started, the stop is 0.4.0's `destroy-tree` |
| an exception, an interrupted thread | the guardian's input is closed in a `finally`, so the tree is continued |
| formwork killed half-way | nothing stays frozen (above). What formwork had not yet ended keeps running. A SIGKILL to formwork's whole process group ends the tree with it, except a member that moved to another group, which stays frozen |
| JVM shutdown hooks | they run: a JVM started by `run` and stopped at its deadline ran its hook **[tested]**. JVMs and Babashka neither block nor ignore SIGTERM (checked in `/proc`) |
| the time it takes | the freeze is bounded by 2 s, and the wait for the guardian by 2 s more. **[measured, Linux, idle]** 6 ms for 1 process, 15 ms for 100, 90 ms for 1,000. Under load (36 busy processes), 0 of 40 stops of a forking command left a process |
| whose processes | only the process `run` started and its descendants. formwork's own REPL daemon is stopped separately. Nothing here, nor any other code path, signals a process formwork did not start |

**Linux and macOS differ** in three ways:
- **Signal masks.** Linux shows them in `/proc`, so a process that blocks or ignores SIGTERM gets
  SIGKILL. macOS's `ps` has no such columns (`ps: sigignore: keyword not found`), so every
  process gets SIGTERM.
- **SIGTERM to a stopped process.** On Linux it ends a stopped process whose action is the
  default at once. On macOS it stays pending until SIGCONT. Both are covered by the final
  SIGCONT.
- **Stop state.** On Linux it is read from `/proc/<pid>/stat`, on macOS from `ps`, which costs a
  process per check.

A process that ignores SIGTERM ends with exit 137 (SIGKILL), others with 143.

Not changed:
- A process that had already left the tree (a daemon that detached itself) is not found, as
  before.
- On Windows, or when the root has already ended, the stop is `destroy-tree`.
- On macOS, a shell stopped while it blocks SIGTERM would still start one more process; this
  was not seen in the 30 macOS stops.
- A tree still changing after 2 s is ended with what was found by then.

### After 0.4.0: the live loop in real sessions **[tested]**

The M1 race (a repaired edit that the project loads before the hook records it, fixed in
b6fc87a) had been covered by automated tests only. On 2026-12-14 it was exercised in real
sessions, with conj-2026 running with its patched watcher (200 ms polling). Each harness ran as
a new unprivileged user, with the formwork 0.4.0 installation from GitHub, in its interactive
terminal interface, with the local Qwen model. Each edit was one the agent was asked to make
one closing parenthesis short, so formwork repaired it. 24 busy processes on 24 CPUs widened
the window between the repair's write and its record (the lint runs in between).

| harness | repaired edits | the project loaded the repair before the hook recorded it | what the agent was told |
|---|---|---|---|
| Claude Code 2.1.346 | 5 (4 under load) | 2: 108 ms and 75 ms before the record | every time, "loaded src/demo/ui/views.clj as you left it" |
| Pi 1.9.1 | 8, under load | 1: 52 ms before | the same |

In each race the load came after the repair reached the disk (36–288 ms after) and was credited
to it. These are demonstrations of the fixed path, not a rate.

parens-to-production 409213d, with the example patch as published, used formwork-report at
`:git/tag "v0.4.0" :git/sha "f501162"`, resolved from GitHub into that user's git cache. Its
own hot reload reported as `hot-reload`. In Claude Code:
- a plain edit to a view was "loaded … as you left it", and the page showed it;
- a repaired edit (one `]` short) was repaired, loaded and shown;
- a call to an undefined function produced clj-kondo's finding and the project's compiler
  message (`Unable to resolve symbol: tt in this context`, line 288, column 58). Stop kept the
  agent working once; the agent reverted the edit, and the reverted text was reported loaded.

Substitutions, as in examples/loop/README.md:
- a stand-in for the Tailwind CLI that writes nothing;
- libvips's tools installed;
- Datomic in memory.

Claude Code offered the project's two MCP servers (`clojure-mcp`, `playwright`). Both were left
disabled: Claude Code recorded that choice in the local copy's `.claude/settings.local.json`,
and neither server ran.


## 9. 0.5.0

0.5.0 adds attached evaluation: an experimental, optional tool, off by default, with which an
agent evaluates code in the developer's own running process ([attach.md](attach.md)). The
decisions are in [nrepl-design.md](nrepl-design.md): R0 for the design, R0c for the owner's
final decisions. The three security reviews are in
[loop-security-review.md](loop-security-review.md). Nothing else in formwork changed in
behaviour, apart from one fix: a tool's deeply nested input no longer ends the MCP server.

### What stayed as it was **[measured]**

The product without attached evaluation: hooks, the MCP server and `formwork doctor`. Measured
with `test/perf/overhead.clj` and the hooks alone, against 0.4.1, alternating, on one machine:
- **Hooks with the tool off:** within the run-to-run spread of 0.4.1's (three rounds:
  SessionStart 93–97 ms against 94; a shell command with nothing changed 87–89 ms against
  86–92; an edit 131–140 ms against 129–136).
- **`formwork doctor`:** 11–15 ms slower in the release candidate. It loaded attached
  evaluation's code to look for a grant store. It now looks for the file itself: 105–109 ms
  against 103–105.
- **Session start:** compared on the same generated projects, because `overhead.clj` builds its
  projects from the tree's own sources, and 0.5.0's are larger. With each tree's own projects,
  0.5.0 looked 30–200 ms slower when cold. On the same projects (two rounds each) the two
  versions were within each other's spread:
  - cold: 172–177, 1,163–1,182 and 1,085–1,209 ms (small, medium, large), against 179–186,
    1,174–1,182 and 1,066–1,137;
  - warm: 92, 116–117 and 529–534 ms, against 92–93, 117 and 527–529.
- Every other operation of `overhead.clj` stayed within 10 ms of 0.4.1's spread.

### Release testing (0.5.0) **[tested]**

Released on 2026-12-14: tag `v0.5.0` (tag object e0267d6) names 1a97fc9. Before the tag, on
the release tree:
- unit tests: 104 tests, 706 assertions;
- end to end: 60 tests, 342 assertions on Linux and 344 on macOS. This includes three real
  nREPL servers (1.5.1 with cider-nrepl 0.58.0, 1.8.0, Babashka's) and the research plan's
  four arms;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and every
  git-dependency check;
- the Pi extension's scenarios;
- clj-kondo without warnings, and `claude plugin validate .`.

CI passed on Linux, macOS and the Pi job at the branch's head (c25e8aa), at the release commit
and at the coordinate commit (53e581f). The formatter download did not fail this time. The
final runs with real harnesses and the local model, on the release candidate, are in
[examples/attach/README.md](../examples/attach/README.md#the-final-runs-050).

From GitHub, each as a new unprivileged user:
- **Pi 1.9.1:** pinned `@v0.5.0`. An unpinned install put back at `v0.4.1` moved to 0.5.0
  with `pi update --extensions`.
- **Claude Code 2.1.346:** a pinned marketplace `#v0.5.0`. A 0.4.1 plugin moved to 0.5.0 with
  `claude plugin marketplace update formwork` and `claude plugin update formwork@formwork`.
- **The command line:** a clone at `v0.4.1` updated with `git pull`, then pinned with
  `git checkout v0.5.0`.
- **formwork-report:** `:git/tag "v0.5.0" :git/sha "1a97fc9" :deps/root "report"`, with empty
  caches. The Clojure CLI resolved one classpath entry, `report/src`, with nothing outside the
  `:dev` alias. Babashka resolved the same with no Java on the `PATH`, and ran no other
  program. formwork's own code was absent in both.
- **Attached evaluation with the installed copies:** conj-2026 78d75fc, adapted with main's
  patches, resolved the library at v0.5.0 from GitHub and reported. `formwork attach` came
  from Pi's installation.
  - In Pi, its dialog admitted the session and the evaluation completed.
  - In Claude Code, the installed plugin and a project `.mcp.json` registered the tool. Claude
    Code first asked whether to use the project's server ("Continue without using this MCP
    server" was the default). With the server in use but the session not admitted, the call
    was refused: "this agent session is not admitted". After `formwork attach --admit`, it
    gave `=> 8`.

The earlier tags are unchanged: v0.2.0 c3e77ca, v0.3.0 3241be2, v0.4.0 f501162, v0.4.1
cbb0d19. The history since v0.4.1 holds no keys, e-mail addresses or private names; its only
local paths are the `/home/you/app` samples in the docs.

Not covered:
- interactive harness sessions on macOS;
- Windows, where attached evaluation is refused;
- Qwen Code, which is refused by design.


## 10. 0.5.1

0.5.1 changes attached evaluation's textual safeguards, and nothing else in behaviour.

### What agent runs showed in 0.5.0 **[read]**

Agent runs with a local model, outside this repository, showed these faults:
- **An opening.** An `ns-unmap` of an application var, sent from the agent's scratch namespace,
  was accepted. The check of definitions applied only when the `ns` parameter named an
  application namespace. In two runs it followed a refusal of a form that held the same
  `ns-unmap`.
- **Two false positives.** `alter-var-root` and `intern` were refused on the agent's own scratch
  definitions.
- **Two forms that were not screened:**
  - `with-redefs` of a `clojure.core` function;
  - reflection with `.setAccessible` into a private field.

### What changed **[tested]**

A call that changes a var or a namespace is judged by its target, as the code's text shows it.
- **The calls:**
  - `alter-var-root`, and `alter-meta!` and `reset-meta!` of a var;
  - `intern`, `ns-unmap` and `ns-unalias`;
  - the methods of `clojure.lang.Var` and `Namespace` that do the same;
  - the bindings of `with-redefs` and `with-redefs-fn`.
- **Accepted:** the agent's own scratch namespace. That is `*ns*` (when the call runs there),
  its full name, a var defined by the same code, or a var named in full.
- **Refused:**
  - another namespace, the developer's `user` and other agents' scratch namespaces included;
  - `*ns*` when the `ns` parameter names an application namespace;
  - a target the text does not show, such as a local, or an unqualified var that is not defined
    by the same code.

  Each refusal says why, and names the scratch namespace.

**Also refused:**
- `.setAccessible` and `.trySetAccessible`;
- `clojure.lang.Namespace/remove`.

**Tests:**
- `attach_test`: 35 new cases of the check (56 in all), and one call through a scripted server.
- `attach_integration_test`: against the three real servers (Babashka's, nREPL 1.5.1 with
  cider-nrepl 0.58.0, and nREPL 1.8.0):
  - an `ns-unmap` of the developer's var is refused, and the var is still there;
  - `alter-var-root` and `intern` of the agent's own definitions complete;
  - an `ns-unmap` in the scratch namespace, named in full, completes.

**Cost of the check** [measured]: below 0.1 ms for a short form, and 4.7 ms for 13,090
characters of code (200 definitions), against 3.4 ms in 0.5.0. Each is the median of 21 runs in
Babashka, taken while other tests ran.

**The tool's description** (MCP and Pi) now says that the application's data and state are the
developer's: the agent changes them only as far as the task asks, by any route, and puts back
what it changes. The README suggests a paragraph for a project's agent instructions. Neither is
measured.

### Release testing (0.5.1 candidate) **[tested]**

On the candidate's commit, on Linux:
- unit tests: 106 tests, 746 assertions;
- end to end: 60 tests, 360 assertions, including the three real nREPL servers and the research
  plan's four arms. A call of `(+ 1 2)` took 17 ms (Babashka's), 22 ms (1.8.0) and 153–159 ms
  (1.5.1 with cider-nrepl), as in 0.5.0;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- the Pi extension's scenarios;
- clj-kondo without warnings, and `claude plugin validate .`.

**CI** on GitHub (Linux, macOS, and the Pi extension on Linux), all jobs passed with the
counts above; end to end gave 362 assertions there, where the Clojure CLI runs the JVM test:
- the release branch, ff00d96: run 50400859950;
- `main` after the merge, d01623f: run 50401892664.

Real harness sessions with a model were not run. The integration with the harnesses is
unchanged, and the owner asked that no experiment be launched. formwork-report is unchanged
apart from its version string, so the coordinate stays `v0.5.0`.

### Release testing (0.5.1) **[tested]**

Released on 2026-12-18: tag `v0.5.1` (tag object 838d5e2) names df39ac7, the release commit on
`main`. CI passed on Linux, macOS and the Pi job at the release commit (run 50403114867: unit
106 tests, 746 assertions; end to end 60 tests, 362 assertions; the reporting library 16 tests,
84 assertions, twice; the Pi scenarios) and at the coordinate commit, d0ad2ba (run
50404680753), which moved the README's install pins to `v0.5.1`.

From GitHub, each as a new unprivileged user, on Linux:
- **Pi 1.9.1:**
  - pinned `@v0.5.1`: df39ac7, `formwork 0.5.1`;
  - a pinned `@v0.5.0` install stayed at 0.5.0 under `pi update --extensions`, and `pi install
    …@v0.5.1` replaced its entry (one package, at 0.5.1);
  - an unpinned install put back at `v0.5.0` moved from 1a97fc9 to d0ad2ba with `pi update
    --extensions`;
  - with no model configured, `pi --mode rpc` listed the extension's `/formwork` command;
    `/formwork version` gave `formwork 0.5.1` and `/formwork` gave the doctor's report.
- **Claude Code 2.1.346:**
  - pinned marketplace `#v0.5.1`, then `claude plugin install`: 0.5.1, enabled;
  - a pinned `#v0.5.0` install stayed at 0.5.0 under `claude plugin marketplace update` and
    `claude plugin update`;
  - `claude plugin marketplace add mapidentity/formwork#v0.5.1` over it was refused ("its
    source doesn't match its extraKnownMarketplaces entry"). Removing the marketplace
    uninstalled the plugin; adding it at `#v0.5.1` and installing gave 0.5.1. The README and the
    release notes now give this route;
  - a 0.5.0 plugin from an unpinned marketplace moved to 0.5.1 with `claude plugin marketplace
    update formwork` and `claude plugin update formwork@formwork`;
  - the installed copy's `bin/formwork doctor`, the command `/formwork:doctor` runs, reported
    0.5.1 from the plugin cache.
- **The command line:** a clone put back at `v0.5.0` updated with `git pull`, then pinned with
  `git checkout v0.5.1`; `formwork` on the `PATH` was that installation.

In every case the doctor reported the defaults as in 0.5.0: "Agent tools: none" (attached
evaluation off), and the live loop enabled at 2000 ms with Stop blocking. `config.clj` and
`loop.clj` are unchanged since `v0.5.0`.

The earlier tags are unchanged: v0.2.0 c3e77ca, v0.3.0 3241be2, v0.4.0 f501162, v0.4.1
cbb0d19, v0.5.0 1a97fc9.

Not covered:
- harness sessions with a model, in either harness;
- macOS and Windows installs (macOS ran in CI only);
- formwork-report from GitHub with empty caches: its code is the same as 0.5.0's, which was
  tested so at the 0.5.0 release.

## 11. 0.5.2

0.5.2 moves formwork's pinned zprint from 1.2.9 to 1.3.0, and changes nothing else in behaviour.

### Why **[read]**

1.3.0 is zprint's latest release. Its changelog lists:
- fixes for styles that could delete code (issue #347) or corrupt it (#348);
- a fix for `:style :sort-require`, which never ended when `:require` was not first (#346);
- two changes of layout: tagged literals, and `:wrap-multi?` off by default for lists.

formwork keeps a formatted form only when its tokens and comments are unchanged
(`format.clj`), so deleted or corrupted code would have been refused, not written. zprint runs
inside formwork's process, so a formatting run that never ends would have held formwork up.
Whether either case reached a formwork user is not known.

### Changed for existing users **[tested]**

The library counts as installed only at the pinned version. In a zprint project set up by
0.5.1, which had only zprint 1.2.9 in the local Maven repository:
- `formwork doctor` showed "Available: no — The zprint library is not installed: run `formwork
  setup` to fetch it (zprint/zprint 1.3.0, from Clojars).";
- `formwork format` stopped with the same message;
- after `formwork setup`, the project formatted with 1.3.0.

Nesting notes are not given in a zprint project without the library (`project.clj`) **[read]**.

### Testing before release **[tested]**

On Linux, as unprivileged users. zprint 1.3.0 was fetched from Clojars into an empty Maven
repository; a second download was identical byte for byte.
- unit tests: 106 tests, 746 assertions;
- end to end: 60 tests, 362 assertions, including the zprint project at the project's width;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- none skipped;
- the Pi extension's scenarios, with Pi 1.9.1;
- clj-kondo without warnings, and `claude plugin validate .` (Claude Code 2.1.346).

zprint 1.3.0 loaded in 135–136 ms in Babashka (five runs), so §7's "about 130 ms" still holds.

### Release testing (0.5.2) **[tested]**

Released on 2026-12-19: tag `v0.5.2` (tag object 215f493) names 8c553b7, the merge of
`release-0.5.2` into `main`, whose tree is the release branch's. CI passed on Linux, macOS and
the Pi job, with the counts above (end to end 362 assertions, the reporting library twice):
- the release branch, 04e2c62: run 50530055383;
- `main` after the merge, 8c553b7: run 50530720116.

From GitHub, each as an unprivileged user, on Linux:
- **Pi 1.9.1:**
  - an unpinned install at 0.5.1 moved from d0ad2ba to 8c553b7 with `pi update --extensions`;
  - pinned `@v0.5.1`, it stayed at df39ac7 under `pi update --extensions`, and `pi install
    …@v0.5.2` replaced its entry (one package, at 8c553b7, 0.5.2);
  - with no model configured, `pi --mode rpc` in a new zprint project: `/formwork version` gave
    `formwork 0.5.2`; `/formwork` showed zprint as not available and named 1.3.0;
    `/formwork setup` fetched it from Clojars; `/formwork` then showed it as available.
- **Claude Code 2.1.346:**
  - a 0.5.1 plugin from an unpinned marketplace moved to 0.5.2 with `claude plugin marketplace
    update formwork` and `claude plugin update formwork@formwork`;
  - a pinned `#v0.5.1` install stayed at 0.5.1 under both updates;
  - adding the marketplace at another tag while it was there was refused, as documented;
    removing it, adding it at `#v0.5.2` and installing gave 0.5.2;
  - the installed copy's `bin/formwork doctor` reported 0.5.2 from the plugin cache.
- **The command line:** a clone at `v0.5.1` updated with `git pull` on `main` (d0ad2ba to
  8c553b7), then pinned with `git checkout v0.5.2`; `formwork` on the `PATH` was that
  installation.

In every case the doctor reported the defaults as in 0.5.0: "Agent tools: none" (attached
evaluation off), and the live loop enabled at 2000 ms with Stop blocking. `config.clj` and
`loop.clj` are unchanged since `v0.5.0`; between `v0.5.1` and `v0.5.2` the code differs only in
the zprint pin and the version strings. The earlier tags are unchanged.

Not covered:
- harness sessions with a model, in either harness;
- macOS and Windows installs (macOS ran in CI only);
- formwork-report from GitHub with empty caches: its code is the same as 0.5.0's.

## 12. 0.6.0

0.6.0 answers two points of a second report from a production code base: "new" notes and
findings are judged against the session's start, and formwork formats with the project's own
formatter installation.

### New since the session began **[tested]**

A report from a project outside this repository showed two faults after shell commands:
- a file restored to the session's starting text, by `git checkout` say, was reported with
  the nesting note it had all along, and a clj-kondo finding it had all along counted as new;
- the nesting note did not say which file it meant, after a command that changed several.

The cause: "new" was judged against the text formwork saw last. After a command, the snapshot
already held the new text. Nothing compared it with the session's start, which formwork keeps
for formatting (`baseline.edn`).

What changed:
- `project/check-file!` takes the text before a command from the caller, and the session's
  starting text from the baseline. A file the command created has no text before it.
- `check/change` drops a nesting note that either earlier text had: the one formwork saw last,
  and the session's start.
- clj-kondo findings are compared with both texts at once (`lint/union-findings`). A finding
  counts as new only if the file now has it more often than either earlier text had. The
  session's start is linted only when something new is left after the first comparison.
- The note reads "Check the nesting in `path` — …".

Tests: `check_test` (a restored file reports nothing, a new mismatch is still reported, a
finding restored from the start is not new, a second unused binding is) and an end-to-end
command sequence in `integration_test`.

**Cost [measured].** `test/perf/overhead.clj`, as an unprivileged user on Linux, alternating
`main` and the branch, two rounds each. Milliseconds for the small, medium and large generated
projects, each the median of 5 warm runs:
- **an edit, valid code:**
  - with the first version: `main` 172/158/187 and 173/163/185, the branch 191/201/223 and
    199/183/207;
  - with the final one: `main` 182/187/192 and 181/198/189, the branch 152/170/194 and
    168/170/192.
- **a shell command, one file changed:**
  - with the first version: `main` 178/187/248 and 170/182/243, the branch 186/192/246 and
    174/189/250;
  - with the final one: `main` 190/197/232 and 181/180/236, the branch 151/192/248 and
    204/173/237.

The first version read the session's start on every edit and was 20–40 ms slower on an edit.
The final one compares with an earlier text only while a note is left to report, and is within
the spread of `main`'s rounds.

### Which installation formats **[tested]**

The same report noted that formwork formatted with its own pinned zprint, while the project ran
zprint at the version it chose. formwork formats only the forms an agent changed, and nesting
notes use the formatter's layout. Both should match what the project's own formatting does, so
the version that matters is the project's. formwork now resolves an *installation*
(`format/installation`), the first of:
1. a program named in configuration;
2. a version the project declares;
3. the formatter's program on the `PATH`;
4. formwork's own library.

The order follows how sure formwork can be that it is the project's version. A configured
program is a statement. A declared version is in the project's files. A program on the `PATH`
is the user's, and probably what they run. formwork's pin is a guess.

**The programs [tested].** zprint 1.3.0's native program (zprintl) and cljfmt 0.16.6's, run as
an unprivileged user:
- **zprint:**
  - It reads the form on stdin and writes it on stdout, with an options map as its argument.
  - It starts in 13–26 ms.
  - `-v` prints the version, on stderr.
  - It evaluates lists in that map with sci: `{:width (+ 10 10)}` gave width 20. sci refused
    `spit`, `System/getenv`, Java field access and `#=`.
  - It reads `~/.zprintrc` as it does in a terminal, and with `:search-config?` it searches the
    working directory upward.
- **cljfmt:**
  - `cljfmt fix -` reads stdin and writes stdout, with its notice on stderr.
  - It starts in 5–20 ms, and `--version` prints the version.
  - By default it ignores a `.cljfmt.clj` in the working directory, with a warning.
  - But `--config path/.cljfmt.clj` evaluated `#=`, even without `--read-clj-config-files`: the
    test created a file.

So formwork:
- runs a program in a private directory of its own (`formatter` under the state directory,
  0700);
- passes zprint the options as a map, and refuses a map that holds a list or a symbol;
- passes cljfmt an `.edn` file as it is, and of a `.clj` file only its own copy of the data,
  read with `#=` evaluation off and checked to read back the same way.

One process runs per changed form, with a 10-second limit.

**Declared versions [read] [judgment].** formwork reads `zprint/zprint`,
`dev.weavejester/cljfmt` and `cljfmt/cljfmt` with a Maven version from:
- `bb.edn`;
- `deps.edn`: `:deps`, then each alias's `:extra-deps`, `:deps` and `:replace-deps`;
- `project.clj`: `:dependencies`, then the profiles.

The first is used, and doctor lists the rest. One version of a library can be loaded per
process. A second module that declares another version is told so and not formatted. The hooks
check one file at a time, with its module's installation. `formwork format` first asks for
the installation of the first file's module, not the root's: the first version asked for
the root's, so at a monorepo root that declares nothing formwork's own version was loaded
first, and a module declaring another version was refused (found while writing the release
notes; `each-module-formats-with-its-own-installation`).
- **The risk:** loading the version in formwork's process from the hooks would give a
  repository a new path. It could name a version that only its own `:mvn/repos` serves. After
  `clojure -P`, formwork would load that jar, for a nesting note, with no one's consent. Before,
  formwork chose the coordinate itself.
- **The answer:** a declared version is loaded only after `formwork setup` has fetched or found
  it and recorded its jar's SHA-256 (`set-up.edn` beside the program directory). A changed jar
  needs setup again.

**Compared with the real programs, as an unprivileged user [tested]:**
- **zprint:** the program and the library (both 1.3.0) produced the same text in a project at
  width 40. A logging wrapper showed one program call per form.
- **cljfmt:** the 0.16.6 program and the 0.13.1 library produced the same text for a sample
  with a custom indent rule. A `.cljfmt.clj` with a regular-expression key gave the same result
  through formwork's copy. One holding `#=(spit …)` was refused: the program was not called,
  and no file was written.
- **Nesting notes:** the two zprint layouts of §7 and a real mistake gave the same notes through
  the program as through the library, at widths 80 and 40. At 40, the first layout is a note in
  both, because it is not zprint's layout at that width.
- **Declared version:** a project declaring zprint 1.2.9, which was already in `~/.m2`, was not
  available until `formwork setup`. Setup recorded the jar's SHA-256, and the project then
  formatted with 1.2.9, although a zprint 1.3.0 program was on the `PATH`.

Tests: `installation_test` (the order, declared versions, stand-in programs for both
formatters, the setup record) and `formatter-installations` end to end (`PATH`,
`:executable false`, the environment variable, trust, a declared version never fetched by
itself). The stand-ins are shell scripts, so CI needs neither program.

**`formwork format` at a monorepo root [tested].** A git repository with a root `.formwork.edn`
choosing zprint (programs off), module `a` declaring zprint 1.2.9 (set up in `a`), and module
`b` declaring nothing, as an unprivileged user:
- `formwork format a/src/a/core.clj` from the root: the first version refused the file
  ("zprint/zprint 1.3.0 is already loaded in this process, so zprint/zprint 1.2.9 cannot be
  loaded beside it."); 0.6.0 formats it with 1.2.9 and names it in the "With …" line.
- Both files in one run: `a`'s is formatted with 1.2.9, and `b`'s line says why it was left.
- `b`'s file alone: formatted with formwork's own 1.3.0.

**Cost [measured].** Resolving the installation reads no more than the hooks read already,
but formwork has more code to load: its namespaces load in 43.5 ms in Babashka, against 39 ms
for 0.5.2 (five runs each). On identical projects, as an unprivileged user on Linux:
- one-file project, the edit hook, 40 runs alternating, twice: 0.5.2 142 and 145 ms, 0.6.0 150
  and 151 ms (medians);
- `overhead.clj`'s small project, 30 runs alternating: 0.5.2 185 ms, with only "new since the
  session began" 182 ms, 0.6.0 181 ms;
- `overhead.clj` itself, built from the same sources for both, two rounds: its edit rows for
  0.6.0 ranged from 7 ms below to 32 ms above 0.5.2's, and one version's cells differed by up
  to 21 ms between its two rounds. The alternating runs above do not show the 32 ms, so it is
  the noise of medians of 5, not the change.

`overhead.clj` builds its projects from the checkout's own sources, so two versions compared
with it as it is time different projects; the comparison in §12's first part did that too.

### Testing before release **[tested]**

On Linux, as unprivileged users, on the release tree:
- unit tests: 114 tests, 812 assertions;
- end to end: 62 tests, 390 assertions;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- none skipped;
- the Pi extension's scenarios, with Pi 1.9.1;
- clj-kondo without warnings, and `claude plugin validate .` (Claude Code 2.1.346).

### Release testing (0.6.0) **[tested]**

Released on 2026-12-20: tag `v0.6.0` (tag object ee90f7c) names e7a6fcc, the merge of
`release-0.6.0` into `main`, whose tree is the release branch's.
- **CI on the release branch failed first, on macOS only** (run 50598880654): one end-to-end
  assertion compared the doctor's program path with the path the test gave, and on macOS the
  temporary directory is reached through a link (`/var/folders` is `/private/var/folders`). The
  doctor showed the real path, which is right. 99e6ded compares with the canonical path.
- CI then passed on Linux, macOS and the Pi job: unit 114 tests, 812 assertions; end to end
  62/390; the reporting library 16/84 twice, with its dependency checks:
  - the release branch, 99e6ded: run 50599391209;
  - `main` after the merge, e7a6fcc: run 50599974726.

From GitHub, each as an unprivileged user with a 0.5.2 install, on Linux:
- **Pi 1.9.1:**
  - an unpinned project install (`pi install -l`) moved from d2c39ae to e7a6fcc with `pi
    update --extensions --approve`; without `--approve`, Pi leaves project packages out and
    reported "already up to date";
  - a user install pinned `@v0.5.2` stayed at 8c553b7 under `pi update --extensions`, and `pi
    install …@v0.6.0` replaced its entry (e7a6fcc, 0.6.0);
  - with no model configured, `pi --mode rpc` in a new zprint project: `/formwork version` gave
    `formwork 0.6.0`; `/formwork` named "the zprint on the PATH: /usr/local/bin/zprint (version
    1.3.0)" as the installation;
  - in a project declaring zprint 1.2.9: `/formwork` showed it as not available; `/formwork
    setup` fetched it from Clojars; `/formwork` then showed it available, with 1.2.9.
- **Claude Code 2.1.346:**
  - a 0.5.2 plugin from an unpinned marketplace moved to 0.6.0 with `claude plugin marketplace
    update formwork` and `claude plugin update formwork@formwork`;
  - a pinned `#v0.5.2` install stayed at 0.5.2 under both updates;
  - adding the marketplace at another tag while it was there was refused, as documented;
    removing it, adding it at `#v0.6.0` and installing gave 0.6.0;
  - the installed copy's `bin/formwork doctor` reported 0.6.0 from the plugin cache.
- **The command line:** a clone on `main` at 0.5.2 updated with `git pull` (d2c39ae to
  e7a6fcc), then pinned with `git checkout v0.6.0`; `formwork` on the `PATH` was that
  installation.

In every case the doctor reported the defaults as in 0.5.0: "Agent tools: none" (attached
evaluation off), and the live loop enabled at 2000 ms with Stop blocking. The earlier tags are
unchanged. formwork-report changed only its version string, so its coordinate stays `v0.5.0`.

Not covered:
- harness sessions with a model, in either harness;
- macOS and Windows installs (macOS ran in CI only), and real formatter programs on macOS;
- formwork-report from GitHub with empty caches: its code is the same as 0.5.0's.

## 13. 0.7.0

0.7.0 lets the user's own configuration trust folders, so that a project's request for
automatic execution is followed without `formwork trust` in each project.

### Why **[read]**

The owner asked for the settings that need trust to be readable from a setting instead,
because `formwork trust` is in effect bound to a session. It is recorded in
`$XDG_CONFIG_HOME/formwork/trusted.edn` by the file's canonical path and content:
- in a development container only the mounted project folder (and the harness's own
  configuration volume) outlive a rebuild, so the record goes with the container; this
  repository's own container mounts `/workspace` and `/root/.claude`, not `~/.config`;
- a fresh cloud session starts without it;
- a new worktree is a new path.

### Decision **[judgment]**

Three places were offered to the owner, who chose the first:
1. **Folders in the user's own configuration**, `{:trust {:projects [...]}}` or `:all`, with
   `FORMWORK_TRUST` for environments whose configuration folder does not last.
2. A project file that git does not track (`.formwork.local.edn`): a clone cannot deliver it.
   Not built.
3. `.formwork.edn` declaring its own trust. Not built: any cloned repository could then run its
   test command or a formatter program from the hooks without a prompt, which SECURITY.md has
   ruled out since 0.2.0.

How it works:
- A trusted folder trusts every `.formwork.edn` below it at any content: neither the path
  record nor the content hash applies, which is what makes it survive. The documentation says
  in each place what that costs: everything cloned or downloaded there is trusted.
- Folders are absolute paths (`~/` expanded). A relative entry would depend on where formwork
  runs; it is ignored and `doctor` names it. Matching is by path component, on canonical paths,
  so `/work` does not cover `/workspace` and a link to the folder works.
- `FORMWORK_TRUST` replaces the configuration's list (`none` empties it), as every invocation
  setting replaces the user's.
- `:trust` is read only from the user's configuration and the variable. In `.formwork.edn` it
  is ignored, and `doctor` says so, so a repository that tries is visible.
- Where a value from `.formwork.edn` needed trust, `config` and `doctor` show what trusted it
  ("trusted by"), and `formwork trust` / `--remove` say when a folder trusts the file anyway.
- Attached evaluation is untouched: `.formwork.edn` cannot switch it on, trusted or not, and
  nothing in configuration grants or admits (the attach test now stubs the new `trust-of`).

### Testing before release **[tested]**

On Linux, as unprivileged users, on the release tree:
- unit tests: 116 tests, 828 assertions (two new: the folder setting and `trust-of`);
- end to end: 63 tests, 414 assertions (one new, `trusted-folders`: the variable, the user
  configuration, `none` replacing it, component matching, a link, a relative entry, the hooks
  running tests under `:all`, `formwork trust` and `--remove`, and a `.formwork.edn` that
  tries to trust itself);
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- the Pi extension's scenarios, with Pi 1.9.1;
- clj-kondo without warnings, and `claude plugin validate .` (Claude Code 2.1.346);
- the edit hook on overhead.clj's small project, 0.6.0 and 0.7.0 alternating, 15 rounds:
  median 178 ms on both **[measured]**. The trust check runs only when `.formwork.edn` asks for
  something that needs it.

One unit test failed for the unprivileged user, and on 0.6.0's tree too: under its umask
(0002) the test's hand-written runtime header was group-writable, so the loop's reader skipped
it before reading its version. The product rule is right; the test now writes the file 0600, as
the library does (6827d41).

### Release testing (0.7.0) **[tested]**

Released on 2026-12-28: tag `v0.7.0` (tag object b2d1df6) names 65d7f86, the merge of
`release-0.7.0` into `main`, whose tree is the release branch's.
- **The first CI run on the release branch got no macOS runner** (run 52269972805: "The job was
  not acquired by Runner of type hosted even after multiple attempts"; GitHub's capacity
  notice for macOS arm64). No test ran there; Linux and the Pi job passed. The same commit,
  pushed under a temporary branch name (since deleted), ran again.
- CI then passed on Linux, macOS and the Pi job: unit 116 tests, 828 assertions; the reporting
  library 16/84 twice, with its dependency checks:
  - the release commit, 7695e60: run 52279654992;
  - `main` after the merge, 65d7f86: run 52281587032.

  The tag's own run (52283597688, on the same commit) passed on Linux and the Pi job, and its
  macOS job again got no runner and was cancelled without a step. The tag's commit has
  passed on macOS in 52281587032; re-running that job needs the owner's GitHub login.

From GitHub, each as an unprivileged user with a 0.6.0 install, on Linux:
- **Pi 1.9.1:**
  - an unpinned project install moved from e7a6fcc to 65d7f86 with `pi update --extensions
    --approve`;
  - a user install pinned `@v0.6.0` stayed under `pi update --extensions`, and `pi install
    …@v0.7.0` replaced its entry;
  - with no model configured, `pi --mode rpc`: `/formwork version` gave `formwork 0.7.0`. In a
    project whose `.formwork.edn` asks for `{:verify {:auto :batch}}`, `/formwork` showed it
    waiting for `formwork trust`; with `{:trust {:projects ["~/trust070"]}}` in the user's
    configuration it showed "batch (formwork (.formwork.edn; trusted by :trust in
    /home/fwpi51/.config/formwork/config.edn, folder /home/fwpi51/trust070))", the trusted
    folder with `~` expanded, and the file's trust.
- **Claude Code 2.1.346:**
  - a pinned `#v0.6.0` install stayed at 0.6.0 under `claude plugin marketplace update` and
    `claude plugin update`;
  - removing the marketplace, adding it at `#v0.7.0` and installing gave 0.7.0;
  - the installed copy's `bin/formwork` reported 0.7.0; in the same kind of project,
    `FORMWORK_TRUST=$HOME/t070` made the request trusted, and `FORMWORK_TRUST=none` left
    `verify/auto` at "off".
- **The command line:** a clone pinned at `v0.6.0` was moved to `main` and updated with `git
  pull` (e7a6fcc to 65d7f86), then pinned with `git checkout v0.7.0`; `formwork` on the `PATH`
  was that installation.

The earlier tags are unchanged. formwork-report changed only its version string, so its
coordinate stays `v0.5.0`.

Not covered:
- harness sessions with a model, in either harness;
- macOS installs (macOS ran in CI only);
- a container rebuilt for real: the folder setting was tried in fresh users' configurations and
  in the environment, which is what a rebuilt container leaves.

## 14. 0.7.1

0.7.1 raises the size of the files formwork follows from 400 KB to 4 MB, and names the files
above it.

### Why **[read]**

The owner reported that formwork ignored large files in a production code base: several are
over 400 KB, the largest 1.7 MB, and most of the owner's evaluation tasks touch one. The limit
(`formwork.files/max-size`, 400,000 bytes) dates from 0.2.0, and the research prototype
(0.1.0) had the same number, so every earlier release and evaluation round had it. Since 0.2.0
the README had listed one of its effects, "a shell command's change is not noticed", and
nothing told a user which files it applied to.

### What the limit left out **[tested]**

The limit applies in `formwork.files/scan`, the walk from which "what changed" is computed.
Tried on 0.7.0, with a 420 KB namespace and a small one in a Babashka project:

| | a file over the limit |
|---|---|
| an edit tool's change (`after-edit`) | checked: repaired, linted |
| `clj_replace_form`, `clj_insert_form` | checked as an edit is: they run the same check on the file |
| a shell command's change (`after-command`; also `clj_check` and the check before each tool of the MCP server) | not noticed |
| Stop: does every changed file read? | not asked: an unreadable file did not hold the stop |
| formatting at the end of a turn (`:batch`, `:finish`) | left out, even after an edit tool's change. `:edit` formats it, since it names the file |
| automatic tests | a change to it alone did not start them; a run started by another change ran its code |
| other files' calls into it | not checked (a wrong arity, an undefined var): its analysis reached clj-kondo's cache only when an edit tool changed it |
| reload before `clj_eval` | reloaded: the REPL servers walk the sources themselves |

### What a large file costs **[measured]**

Milliseconds, one run each, the separate processes a hook starts, on generated namespaces of
small functions (a Babashka project, Linux, the development container); the 3,989,961-byte file
with the release's limit, the others with the limit lifted:

| file | session start | shell command's change, with a repair | edit tool's change | formatting at the end of a turn |
|---|---:|---:|---:|---:|
| 1.7 MB | 1,789 | 13,730 | 8,329 | 1,451 |
| 3,989,961 bytes | 4,257 | 33,939 | 21,029 | 3,119 |
| 5 MB | 5,571 | 43,682 | 26,886 | 3,977 |
| 10 MB | 13,665 | 101,538 | 66,874 | 9,208 |

A shell command that changed nothing took about 100 ms at every size: only stamps are compared.
Of an edit tool's change to the 1.7 MB file (about 7 s in the process): clj-kondo on the new
text 1.8 s and on the text before 1.8 s, the nesting rule over the whole file 2.2 s, reading it
0.25 s. A shell command's change adds the hashing, the repair and its second lint.

### Decision **[judgment]**

- **4 MB.** Ten times the old limit and more than twice the largest file reported; the slowest
  path just under it, a shell command's change that needs a repair, took 34 s, within the 60 s
  Claude Code gives a hook by default (Pi's extension waits 120 s). An edit tool's change to a
  file of any size was already checked: in 0.7.0 one to a 10 MB file took 67 s.
- **Still a limit.** Generated code and data dumps (`.edn` too) cost the same per MB when a
  build command rewrites them.
- **Named.** `formwork.files/oversized` walks the same tree. `doctor` lists the files, and the
  session's start tells the user once per set of files (`[:oversized paths]` in `told.edn`), as
  Claude Code's `systemMessage` and in Pi as a notification.
- **No setting.** A configuration key makes a minor release (RELEASING.md); with the files above
  the limit named, this fix did not need one.
- **Not changed:** the check itself. Running the nesting rule on the changed forms only, and
  keeping the lint of the text before, would make a large file's check cheaper; that is for a
  later release.

### Testing before release **[tested]**

On Linux, as root and as unprivileged users, on the release tree:
- unit tests: 118 tests, 831 assertions (two new: the limit splits `scan` from `oversized`,
  and sizes for people);
- end to end: 64 tests, 423 assertions (421 as root; one new, `large-files`: a 420 KB namespace whose change
  by a shell command is repaired, whose change alone runs the tests, and which end-of-turn
  formatting includes; a 4.8 MB file named once at the session's start and by `doctor`). With
  0.7.0's limit the new test fails at each of these;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- the Pi extension's scenarios, with Pi 1.9.1;
- clj-kondo without warnings, and `claude plugin validate .`;
- overhead (`test/perf/overhead.clj`, one run each of 0.7.0 and 0.7.1, warm medians): session
  start 109 → 111, 148 → 152 and 701 → 729 ms (small, medium, large), `doctor` 124 → 126,
  127 → 145 and 124 → 148 ms: the second walk, for the files above the limit. The edit hook is
  unchanged; on a 5-file project of formwork's own sources, 0.7.0 and 0.7.1 alternating, 15
  rounds: medians 353 and 346 ms **[measured]**.

### Release testing (0.7.1) **[tested]**

Released on 2026-12-28: tag `v0.7.1` (tag object 72960a1) names 44d0bee, the merge of
`release-0.7.1` into `main`, whose tree is the release branch's.
- CI passed on Linux, macOS and the Pi job: unit 118 tests, 831 assertions; the reporting
  library 16/84 twice, with its dependency checks:
  - the release commit, 5d39f68: run 52339995502;
  - `main` after the merge, 44d0bee: run 52342234219 (its macOS job waited 10 minutes for a
    runner);
  - the tag: run 52345394742 passed on Linux and the Pi job; its macOS job got no runner ("The
    job was not acquired by Runner of type hosted even after multiple attempts", with GitHub's
    capacity notice for macOS arm64) and was cancelled without a step. The tag's commit has
    passed on macOS in 52342234219; re-running that job needs the owner's GitHub login.

From GitHub, each as an unprivileged user with a 0.7.0 install, on Linux, in a Babashka
project with a 450 KB namespace and a 4.4 MB data file:
- **Pi 1.9.1:**
  - an unpinned project install moved from 65d7f86 to 44d0bee with `pi update --extensions
    --approve`;
  - a user install pinned `@v0.7.0` stayed under `pi update --extensions`, and `pi install
    …@v0.7.1` replaced its entry;
  - with no model configured, `pi --mode rpc`: the session's start notified "formwork: 1
    Clojure file is too large to follow (4 MB or more): src/demo/data.clj (4.4 MB). …";
    `/formwork version` gave `formwork 0.7.1`, and `/formwork` named the data file under "Not
    followed". The installed copy repaired a delimiter that a script had dropped from the
    namespace (`after-command`).
- **Claude Code 2.1.346:**
  - a pinned `#v0.7.0` install stayed at 0.7.0 under `claude plugin marketplace update` and
    `claude plugin update`;
  - removing the marketplace, adding it at `#v0.7.1` and installing gave 0.7.1;
  - the installed copy's hooks: SessionStart returned the notice as `systemMessage`, and a
    `Bash` PostToolUse after a script's change to the namespace returned the repair as
    additional context; `doctor` named the data file.
- **The command line:** a clone pinned at `v0.7.0` was moved to `main` and updated with `git
  pull` (65d7f86 to 44d0bee), then pinned with `git checkout v0.7.1`; `formwork` on the `PATH`
  was that installation, watched the namespace but not the data file, and repaired the
  namespace after a script's change.

The earlier tags are unchanged. formwork-report changed only its version string, so its
coordinate stays `v0.5.0`.

## 15. 0.8.0

0.8.0 makes the size limit of the files formwork follows a setting, and has formwork say what
to do about a file above it.

### Why **[read]**

The owner, on 0.7.1's 4 MB: "This is a good default. Still, it should be a setting. When a
limit is encountered the suggestion should be done to either split files into smaller ones or
increase the limit and accept slower."

### Decision **[judgment]**

- **The setting** is `:files {:max-mb N}` (MB of 1,000,000 bytes, a positive number, fractions
  allowed), named after `:loop {:wait-ms}`, with `FORMWORK_FILES_MAX_MB` and the precedence of
  every setting. Anything else is ignored, as for the other settings. It needs no trust: it runs
  nothing, and the worst a repository's `.formwork.edn` can do with it is make checks slow,
  which `doctor` shows with the setting's source.
- **Read where the scan starts** (`formwork.project/max-bytes`), from the configuration on each
  scan: reading it took 0.19 ms **[measured]**, so nothing is cached, and a long-running MCP
  server sees a changed setting. In a monorepo the root's setting applies to the session.
- **The suggestion** is made to the user, in `doctor` and in the session's start notice (once
  per set of files, so a changed limit or a new file is told again): split the file, or raise
  the limit to just above the largest file (MB rounded down, plus one, since a file of N MB is
  left out) and accept slower checks. Not in the agent's tool results: splitting a file is the
  developer's decision, and a note there could set an agent splitting files on its own.
- **The hooks after a tool may run for 300 s.** A raised limit is only real if its checks can
  finish. The edit hooks had 60 s (Claude Code's default, Qwen Code's example settings) and 120 s
  in Pi. Past that the harness stops the hook, and the change has been recorded as seen without
  being checked: the silent case 0.7.1 removed. At about 8 s per MB, 300 s covers about 37 MB.
  `doctor` warns about a limit above 30 MB, and for a file above 30 MB the advice is to split it
  only. A hook takes long only when the work does: ordinary checks are unchanged, and formwork's
  own test runs keep their deadlines.
- A configuration key and changed hook timeouts make a minor release (RELEASING.md).

### Testing before release **[tested]**

On Linux, as root and as unprivileged users, on the release tree:
- unit tests: 120 tests, 848 assertions (new: the setting's forms and sources, with the values
  ignored; the advice for one file, several, and above 30 MB);
- end to end: 64 tests, 433 assertions (431 as root). `large-files` now also covers the
  advice in the notice and `doctor`, the limit from `FORMWORK_FILES_MAX_MB` (5 MB follows the
  4.8 MB file; 40 MB brings the warning) and from `.formwork.edn` (0.3 MB leaves both files out,
  names them, is told again as a new set, and a shell command's change to the 420 KB file goes
  unnoticed);
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- the Pi extension's scenarios, with Pi 1.9.1;
- clj-kondo without warnings, and `claude plugin validate .`;
- overhead (`test/perf/overhead.clj`, one run each of 0.7.1 and 0.8.0, warm medians): every row
  within run-to-run noise (session start 111/111, 152/142, 729/699 ms; edit 199/174, 191/182,
  233/249 ms). The edit hook on a 5-file project of formwork's own sources, 0.7.1 and 0.8.0
  alternating, 15 rounds: medians 348 and 344 ms **[measured]**.

One unit test failed once as root and passed when run again: `a-revocation-stops-the-next-form`
was told the fake nREPL server "listens on more than the loopback interface". Its port, chosen by
the operating system, was 35035, which Docker's embedded DNS server also listens on, at
127.0.0.11. formwork's listener check counts every listening socket on the port, and accepts
only 127.0.0.1, ::1 and ::ffff:127.0.0.1, so it refused: the conservative rule working as
designed, met by a coincidence of ports in a container. Not changed here.

### Release testing (0.8.0) **[tested]**

Released on 2026-12-28: tag `v0.8.0` (tag object b779a58) names b609af5, the merge of
`release-0.8.0` into `main`, whose tree is the release branch's.
- CI passed on Linux, macOS and the Pi job: unit 120 tests, 848 assertions; the reporting
  library 16/84 twice, with its dependency checks; the Pi extension's 12 scenarios:
  - the release commit, a808ad7: run 52353895498;
  - `main` after the merge, b609af5: run 52373040288. Its first attempt failed in the Pi job's
    install step (Babashka, clj-kondo and Pi), after 6 s and before any test; the Linux job
    had installed the same Babashka and clj-kondo at the same time, and each download answered
    afterwards. The same commit, pushed under a temporary branch name (since deleted), passed
    every job (run 52376358515), and the owner's re-run of the failed job passed;
  - the tag: run 52379528061 passed on Linux and the Pi job; its macOS job got no runner ("The
    job was not acquired by Runner of type hosted even after multiple attempts", with GitHub's
    capacity notice for macOS arm64) and was cancelled without a step. The tag's commit has
    passed on macOS in 52373040288 and 52376358515; re-running that job needs the owner's
    GitHub login.

From GitHub, each as an unprivileged user with a 0.7.1 install, on Linux, in a Babashka project
with a 450 KB namespace and a 4.4 MB data file:
- **Pi 1.9.1:**
  - an unpinned project install moved from 44d0bee to b609af5 with `pi update --extensions
    --approve`;
  - a user install pinned `@v0.7.1` stayed under `pi update --extensions`, and `pi install
    …@v0.8.0` replaced its entry; the installed extension waits 300 s for the checks after a
    tool;
  - with no model configured, `pi --mode rpc`: the session's start notified that the data file
    is too large to follow, with the advice and `{:files {:max-mb 5}}`; `/formwork` showed
    "Followed files: smaller than 4 MB (default)" and the same advice under "Not followed".
    With `{:files {:max-mb 5}}` in `.formwork.edn`, `/formwork` showed "smaller than 5 MB
    (formwork (.formwork.edn))" and nothing under "Not followed", and the installed copy
    restored a bracket that a script had dropped from the data file (`after-command`, 26 s).
- **Claude Code 2.1.346:**
  - a pinned `#v0.7.1` install stayed at 0.7.1 under `claude plugin marketplace update` and
    `claude plugin update`;
  - removing the marketplace, adding it at `#v0.8.0` and installing gave 0.8.0, whose
    PostToolUse and PostToolUseFailure hooks have a 300 s timeout;
  - the installed copy's hooks: SessionStart returned the notice with the advice as
    `systemMessage`; with `FORMWORK_FILES_MAX_MB=5`, a `Bash` PostToolUse after a script's
    change to the data file returned the repair as additional context (26 s), and `doctor`
    showed "smaller than 5 MB (invocation)".
- **The command line:** a clone pinned at `v0.7.1` was moved to `main` and updated with `git
  pull` (44d0bee to b609af5), then pinned with `git checkout v0.8.0`; `formwork` on the `PATH`
  was that installation, followed the data file under the project's `{:files {:max-mb 5}}`,
  and restored it after a script's change (27 s).

The earlier tags are unchanged. formwork-report changed only its version string, so its
coordinate stays `v0.5.0`.

Not covered: harness sessions with a model, in either harness (the edit hooks' new timeouts
were read from the installed settings, not met by a slow check in a live session); macOS for the
install checks.

## 16. 0.9.0

0.9.0 says what a change breaks in other files, and checks the files one command changed against
each other as the command left them.

### Why **[tested]**

A comparison with other tools led to a two-file test of 0.8.0: `app.b` calls `app.a/total`, and
an edit of `app.a` gives `total` another argument. Nothing was said: not after the edit, not at
the agent's stop, and not after a later edit of `app.b` either. The same for a rename. Two
reasons:
- only the changed file was linted;
- a finding is new when the text before the change did not have it, with both texts linted
  against the *current* analysis cache. The caller's old text has the error too once `app.a` is
  changed, so its own next edit counted it as old.

### Decision **[judgment]**

- **What the change caused** is the difference between two lints of the *other* files: next to the
  changed file's text before, and next to its text after (`formwork.callers`). Their own text is
  the same both times, so nothing else can differ. Both runs get the texts themselves and no
  analysis cache, so they depend on nothing formwork did earlier, and leave nothing behind.
  A var known only through the cache is unknown in both runs and drops out.
- **When.** Only when the change touched what others can see: a public var that is new, gone,
  private now, or has other arities, or became a macro or a function. clj-kondo's
  var-definitions tell this. New vars count because the caller may have been written first.
- **Which files.** The ones whose text has the namespace (also through a prefix list) and the
  var's name. That is cheap, and lets through too much rather than too little.
- **What is said**: what will not compile or run, as the project reports it, in one note that
  names the change as the cause; at most 12 places, and the number of the others. Said once,
  at the change.
- **The agent's stop is not held for it.** A stop is held for what nothing else would tell (a
  file that does not read, failing tests). A caller left broken on purpose, in the middle of a
  larger change, is the agent's business once it has been told.
- **One module.** Modules of a monorepo have their own clj-kondo configuration and cache, and
  need not be loaded together.
- **A command that changed several files** first brings the cache up to date for all of them, and
  only then checks each. They were checked one after the other, so a file was compared with
  definitions from before the command when its turn came first.
- A new kind of note in the agent's results makes a minor release (RELEASING.md).

clj-kondo's `:analysis` cannot be had along with the lint without its cost: asked for the
definitions without the usages, clj-kondo (v2026.12.07) reports next to no findings, no
unresolved symbol and no wrong arity **[tested]**. So the definitions are read by runs of
their own, next to the lint.

### Checked against a full lint **[measured]**

On clojure-lsp's library (its `src` and `test`), with clj-kondo on all files, before and after, as
the reference:

| | 0.8.0 | 0.9.0 |
|---|---:|---:|
| 100 random public functions renamed or given one more argument: 374 places broken, in 85 cases | not run (it does not look at other files) | the same places in all 85, nothing in the other 15 |
| 60 commits replayed as one command each: errors reported | 53 | 7 |
| … that the reference does not have | 46, in 14 commits | 0 |
| … that the reference has and the notes lack | 0 | 0 |

The 7 are in new code of three commits, and look like threading through macros clj-kondo does not
know **[judgment]**. No note said that a commit broke another file, and the reference agrees.
The commits are the project's own, so this shows the absence of false alarms; the random changes
show that breakage is found.

### Cost **[measured]**

One generated project of 2,797 files (formwork's own sources, copied, with 300 files using one
function), 0.8.0 and 0.9.0 alternating, medians of 5, in ms:

| hook after | 0.8.0 | 0.9.0 |
|---|---:|---:|
| an edit to a function's body | 213 | 221 |
| an edit that adds a function | 220 | 329 |
| an edit that changes an arity, 3 callers | 178 | 312 |
| an edit that changes an arity, 297 callers | 179 | 385 |
| a command that adds a function to one file | 271 | 364 |
| a command that changes an arity in 12 files (2 runs) | 1,160 and 1,173 | 2,332 and 2,383 |
| a command that changes 40 files, no public var (2 runs) | 944 and 966 | 953 and 968 |

Reading the files is most of it: one after the other with `slurp` it took 214 ms, so they are read
as bytes, by up to 8 threads (this machine has 24).

### Testing before release **[tested]**

On Linux, as root and as an unprivileged user, on the release tree, all suites at the same time:
- unit tests: 124 tests, 884 assertions (new: `callers-test`, and a locked clj-kondo cache);
- end to end: 68 tests, 452 assertions (450 as root). New: callers broken by an edit, a form edit
  and a command, in a module of a monorepo, a caller written first, the edit that mends an
  unreadable file, and a command that renames a function in all files at once;
- the reporting library: 16 tests, 84 assertions, in Babashka and on the JVM, and the
  git-dependency checks;
- the Pi extension's 12 scenarios;
- clj-kondo without warnings, and `claude plugin validate .`;
- overhead (`test/perf/overhead.clj`, one run each of 0.8.0 and 0.9.0, warm medians for 5, about
  130 and about 2,500 files): session start 101/105, 127/133, 639/632 ms; edit 163/176, 172/176,
  212/222 ms; a shell command that adds a function to one file 159/172, 160/200, 239/358 ms.

Two failures on the way, both with many suites running at once:
- `parallel-checks-lose-nothing` found a defect that 0.8.0 has too: clj-kondo waits about 1.5 s
  for its cache and then fails, and formwork dropped that edit's diagnostics. Of 322 checks started
  12 to 100 at a time, 0.8.0 lost 16. formwork now tries again, up to ten times, and lost none.
- `loader-feedback-and-stopping` failed once: the test's own watcher had not reported within the
  wait. It passed alone and in three runs under load, as it did with 0.8.0. Not changed.

### Release testing (0.9.0) **[tested]**

Released on 2026-12-31: tag `v0.9.0` (tag object 94ad390) names 11a9c41, the merge of
`release-0.9.0` into `main`, whose tree is the release branch's.
- CI passed on Linux, macOS and the Pi job: unit 124 tests, 884 assertions; end to end 68 tests,
  452 assertions; the reporting library 16/84 twice, with its dependency checks; the Pi
  extension's 12 scenarios:
  - the release commit, eecd468: run 52885924821, under a temporary branch name (since deleted).
    Its first two runs, 52865160528 and 52871587123, passed on Linux and the Pi job; their macOS
    jobs got no runner ("The job was not acquired by Runner of type hosted even after multiple
    attempts", with GitHub's capacity notice for macOS arm64) and were cancelled without a step;
  - the release branch's last commit, 8ac96fa, which changes only the date in CHANGELOG.md: run
    52887342520;
  - `main` after the merge, 11a9c41: run 52887342830;
  - the tag: run 52888044790.

From GitHub, each as an unprivileged user with a 0.8.0 install, on Linux:
- **Pi 1.9.1:** an unpinned project install moved from b609af5 to 11a9c41 with `pi update
  --extensions --approve`. A user install pinned `@v0.8.0` stayed under `pi update --extensions`,
  and `pi install …@v0.9.0` replaced its entry. With no model configured, `pi --mode rpc` loaded
  the extension and answered `/formwork`.
- **Claude Code 2.1.346:** a pinned `#v0.8.0` install stayed at 0.8.0 under `claude plugin
  marketplace update` and `claude plugin update`. Removing the marketplace, adding it at `#v0.9.0`
  and installing gave 0.9.0 at 11a9c41.
- **The command line:** a clone pinned at `v0.8.0` was moved to `main` and updated with `git pull`
  (b609af5 to 11a9c41), then pinned with `git checkout v0.9.0`; `formwork` on the `PATH` was that
  installation.

With each installed copy, the hook command was given the events of a session in a new project of
two files, where `app.b` calls `app.a/total`:
- an edit that gives `total` a second argument: the note named `src/app/b.clj:5:18`;
- the edit that fixes the caller: nothing;
- a command that renames the function in both files: nothing;
- a command that renames it in `app.a` only: the note named `src/app/b.clj:5:19`.

The earlier tags are unchanged. formwork-report changed only its version string, so its
coordinate stays `v0.5.0`.

Not covered: harness sessions with a model, in either harness; the note through the installed Pi
extension (the installed copy's hook command was run instead; the extension's own scenarios run in
CI); macOS for the install checks.
