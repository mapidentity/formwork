# Migrating from a research-era installation

Until 2026-12-12, `github.com/mapidentity/formwork` held both the research and the formwork
package. Since then:
- the research is at
  [mapidentity/formwork-research](https://github.com/mapidentity/formwork-research), with its
  full history, the tag `v0.1.0` and every old commit;
- `github.com/mapidentity/formwork` is a new repository holding only the product, from version
  0.2.0, with a history of its own.

If you installed formwork before that date, your installation still points at the old URL,
which now serves the new repository. Reinstalling once is the clean way to switch over.

## Find what you have

```sh
formwork doctor          # from 0.2.0 on: shows which installation runs, and any other `formwork` on the PATH
command -v formwork      # a manual installation: where the `formwork` on your PATH is
ls -l "$(command -v formwork)"
```

`formwork version` exists from 0.2.0 on. An older formwork prints its usage instead.

## Pi

A research-era checkout holds the research history and results: about 215 MB on disk, against
0.7 MB now. `pi update --extensions` moves it to the new history, but the old history (24 MB)
stays on disk. Reinstall instead:

```sh
pi remove git:github.com/mapidentity/formwork
pi install git:github.com/mapidentity/formwork
```

- **Project installs**: the same with `-l` in the project. Pi asks for project trust, or pass
  `--approve`.
- **Pinned to `@v0.1.0`**: that tag exists only in the research repository. Replace the entry
  with `git:github.com/mapidentity/formwork@v0.2.0` (or no pin). Or, to keep running the
  prototype, use `git:github.com/mapidentity/formwork-research@v0.1.0`.
- **Stale checkouts**: if `pi remove` leaves `~/.pi/agent/git/github.com/mapidentity/formwork`
  (or `.pi/git/…` in a project) behind, delete that directory and install again.

## Claude Code

```sh
claude plugin uninstall formwork@formwork
claude plugin marketplace remove formwork
claude plugin marketplace add mapidentity/formwork
claude plugin install formwork@formwork
```

`claude plugin marketplace update formwork` followed by `claude plugin update formwork@formwork`
also moves an existing install from 0.1.0 to 0.2.0. Both ways leave the 0.1.0 copy (about
190 MB, as it holds the research results) in `~/.claude/plugins/cache/formwork/formwork/0.1.0`,
which can be deleted.

If you added formwork's hooks to `~/.claude/settings.json` or `.claude/settings.json` by hand
(the `"command": "formwork hook"` entries from `adapters/claude-code/settings.json`), remove
them when you use the plugin. Otherwise every hook runs twice, once for each installation.

## Manual installations: clone and link

In the old repository the launcher was `formwork/bin/formwork` inside the checkout. Now it is
`bin/formwork` at the root.

```sh
rm ~/.local/bin/formwork                                  # the old link (check it first: ls -l)
git clone https://github.com/mapidentity/formwork
ln -s "$PWD/formwork/bin/formwork" ~/.local/bin/formwork
formwork doctor
```

Then:
- delete the old checkout;
- update every hook or MCP setting that names the old path (Qwen Code's `.qwen/settings.json`,
  Codex CLI, an `mcpServers` entry);
- if `formwork doctor` reports "ANOTHER installation" on the PATH, remove or relink that one.
  The hooks of Pi and Claude Code always run their own installation, but a `formwork` typed in
  a shell, the agent's included, runs the first one on the PATH.

## The JVM guard

If you ran `formwork guard on` with an old version, run it again with the new one. It replaces
the old guard files in `~/.local/share/formwork`. `formwork guard off` removes the guard. The
guard never referred to the checkout, so deleting the old checkout does not break your Clojure
CLI.

## What changed for configuration

- `.formwork.edn` keys are the same.
- **A project's `{:verify {:auto …}}` now needs `formwork trust`** before it runs anything. Your
  own setting (`FORMWORK_VERIFY`, the user configuration) does not.
- Exit status 3 now means that formwork itself failed (it was 2, the usage-error status).
- `formwork replace-sexp` and the stdio REPL mode are gone.
- State is kept as before, under `~/.cache/formwork/`. It may be deleted at any time.

All changes are listed in the [changelog](../CHANGELOG.md).
