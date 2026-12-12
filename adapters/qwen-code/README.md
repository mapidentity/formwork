# formwork hooks for Qwen Code

Status: **run inside Qwen Code 0.29.9** (`npm install -g @qwen-code/qwen-code@0.29.9`, Node 22,
Linux), headless (`qwen --yolo --output-format stream-json -p "…"`, OpenAI-compatible endpoint),
on 2026-12-11: scripted sessions against a stub model server with these files and the formwork
build of 13:06; before that build, one session with a real model (9 model requests, tests green
at the end). Everything below was observed in the scripted sessions unless marked *unverified*.

## Install

`settings.json` runs the tests after every batch of tool calls (`PostToolBatch`, budget 11 s: Qwen
Code waits only 15 s for that hook); `settings.stop-only.json` only when the agent wants to stop.

- Project: copy one of them to `<project>/.qwen/settings.json` (or merge its `hooks`). Headless
  runs load project hooks only from a trusted folder, with or without `--yolo`: that takes both
  `{"security": {"folderTrust": {"enabled": true}}}` in `~/.qwen/settings.json` and
  `{"/absolute/path/of/project": "TRUST_FOLDER"}` in `~/.qwen/trustedFolders.json`. Otherwise no
  hook runs (stderr: `Project hooks in .qwen/settings.json were not loaded: …`).
- User: merge `hooks` into `~/.qwen/settings.json`; these load without any trust setting.
- `command` is `formwork`: put `bin/formwork` on the `PATH`, or write its full path. Hooks get the
  environment of the `qwen` process, which needs `bb` on the `PATH` (`clj-kondo` for diagnostics;
  the project's own runtime, e.g. `clojure` and `java`, only to run its tests).
- Keep `"$version": 4`; without it Qwen Code rewrites the file (adds the key) when it starts.

## What the model sees

| situation | text | where |
|---|---|---|
| `edit` / `write_file` left unbalanced delimiters; the file is repaired on disk | ``Unbalanced delimiters were fixed automatically to match the indentation — line 28: added `)`. That line now reads:`` + the line | end of that call's tool result |
| a shell command did the same, whether it exited 0 or not (`sed -i … && clojure -M:test`) | the same after `src/sales/transform.clj: `, plus `(The command ran before this fix; run it again if it loaded that file.)` | end of that call's tool result |
| the change introduced a clj-kondo finding | `clj-kondo found 1 new problem in src/sales/extra.clj:` + `5:10 error: Unresolved symbol: y` | end of that call's tool result |
| a changed file does not read and cannot be repaired | `WARNING: this file does not read as Clojure — … Nothing in it can be loaded until this is fixed.`; when the agent stops, `src/sales/bad.clj does not read as Clojure: … The tests were not run.` | end of that call's tool result; then a new `user` message, and the turn continues |
| Clojure files changed, `settings.json` | `Tests were run automatically after your changes: 3 failures, 5 errors in 5 of 6 tests.` + the first failures, or `… all 1 pass (1 assertion).` | end of the tool result of the last call of the batch; `Stop` then adds nothing |
| the same, suite slower than 11 s | `(The tests take longer than 11 s, so they are not run after every change here. Run them yourself when you need them; they are run once more when you finish.)`; the failure report when the agent stops | end of the tool result of the last call of that batch; then a new `user` message |
| tests fail, `settings.stop-only.json` | the failure report when the agent ends its turn; the turn continues | a new `user` message |

A note follows the tool's own text after an empty line, inside the `tool` message of the call.
A whole-suite run the agent starts itself (passing or failing) is not followed by a second report.

## Limitations found

1. Qwen Code HTML-escapes hook text that goes into tool results: `<` and `>` arrive as `&lt;` and
   `&gt;` (`(->> xs …)` in a test report reads `(-&gt;&gt; xs …)`). The `Stop` text is verbatim.
2. `Stop` blocks once per prompt: `stop_hook_active` stays true afterwards, also after further
   edits. The stop-only variant thus delivers one test report, and a file that still does not
   read after the "does not read" block stays that way.
3. A repair changes the file behind Qwen Code's back: the next `write_file` to it is refused
   ("has been modified since you last read it") until it is read again; the next `edit` is
   applied if `old_string` still matches, with a notice and an excerpt of the file.
4. `PostToolBatch` also fires after read-only batches: one formwork start (about 60 ms) each.
5. Suites slower than 11 s: the first batch with changes waits 11.1 s for the note above; later
   batch hooks return in about 60 ms and `Stop` (18 s here) delivers the report. The wait and the
   note come back in every new session. (In the build tested here they also came back after each
   whole-suite run the agent started itself; fixed afterwards — the fix was checked with synthetic
   hook events, not inside Qwen Code.)

Fixed after the first test, verified in re-runs (see the table): changes made by a shell command
that exits non-zero, the second report after the agent's own failing run, the lost slow report.

*Unverified:* the interactive UI, `SessionStart` on resume / compact / clear, sub-agents,
sandboxed tool execution, other versions, a real model with the current files, suites slower than
the `Stop` timeout. `formwork hook --verify each` on `PostToolUse` ran with the earlier build only.
The matchers also take tools of MCP servers (`mcp__.*`: Qwen Code 0.29.9 names them
`mcp__<server>__<tool>`), added after these sessions and checked with synthetic hook events only;
so are monorepo roots (a session started at the root of a repository whose Clojure projects are
below it).
