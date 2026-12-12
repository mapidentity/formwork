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
| formatting (`formwork format`, `:format {:auto …}`) | off | no: cljfmt and zprint run inside formwork; their configuration is read as data (`.cljfmt.clj` with `#=` evaluation off; zprint refuses functions given as data) | you, or the project's `.formwork.edn` (formatting only rewrites layout, and checks that it did) |
| `formwork format --project-command` | on request | **yes**: the project's own formatting command | you, each time |
| automatic verification (`:verify {:auto …}`) | off | **yes**: the project's test command, from hooks, without a prompt from the harness | **you**: an option, `FORMWORK_VERIFY`, your user configuration, or `formwork trust` for the project's `.formwork.edn` (that file's content; a change needs trusting again) |
| `formwork verify`, `formwork test`, `clj_test` | on request | **yes**: the project's test command or test runner | the caller: you, or the agent through a tool the harness lets it use |
| `formwork eval`, `clj_eval` (REPL) | off | **yes**: any code, in a long-lived project process | opt-in tool (`:tools`); then the agent |
| `formwork snapshot --deps`, REPL start | on request | **yes** for Leiningen (`project.clj` is a program) and for dependency resolution (`clojure -Spath`, `bb`), which may download | the caller |
| `formwork guard on` | on request | no; adds one dependency to your `~/.clojure/deps.edn` (its guard files live in `~/.local/share/formwork`), so your own JVM test runs get the deadline and short reports; `formwork guard off` removes it | you |
| `formwork setup` | on request | no; downloads clj-kondo (Babashka's pod registry, GitHub) and the formatter library (Clojars, Maven Central) | you |

Discovering a project's commands (bb tasks, `deps.edn` aliases, `Makefile` targets,
`package.json` scripts) only *reads* files. A discovered command runs only for its purpose
(`test`, `fmt`) and only when one of the authorities above asks for it. formwork never runs
commands found in documentation.

## The harness's permissions

Hooks and extensions run outside the harness's per-tool permission prompts. That is why nothing
that executes project code runs from a hook unless you switched it on (or trusted the project's
request): a cloned repository cannot make your agent's hooks run its commands. When the agent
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

## Environment and credentials

Commands formwork starts (tests, the REPL, formatting commands) inherit the harness's
environment, as they would in your terminal: API keys and tokens in that environment are
visible to the project's tests. Start the harness with a reduced environment if that matters.
formwork itself sends nothing anywhere; the only network access is `formwork setup`. Its state
(file snapshots, caches) is kept under `~/.cache/formwork`, readable only by you.

## Supply chain

formwork has no dependencies of its own beyond Babashka: everything else it uses is built into
Babashka. `formwork setup` fetches pinned versions (clj-kondo 2026.12.07 through Babashka's pod
registry, over HTTPS; cljfmt 0.13.1 or zprint 1.2.9 from Clojars, with the repositories'
checksums). The Pi extension uses only Node's standard library and what Pi itself provides. The
repository and its whole history were scanned for credentials before release 0.2.0.
