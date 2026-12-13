# The live loop, end to end: a local patch for conj-2026

An example, not part of formwork: three report calls in a project's own watcher and one new
message type in its inspector, so that an AI coding agent hears whether its edits loaded, and
gets the place the developer Shift+clicked with their next message. See
[docs/loop-design.md](../../docs/loop-design.md).

The project is [conj-2026](https://github.com/mapidentity/conj-2026) (MIT): a small recipe site
with a file watcher and a browser inspector that maps every element to its source position.
The patch is against commit 78d75fc and is not proposed upstream.

| File | Change |
|---|---|
| `deps.edn` | the `:dev` alias adds formwork-report (`:local/root "../formwork/report"`: a formwork checkout next to the project) |
| `dev/dev/watcher.clj` | `report/watching!` when the watcher starts; `report/load!` around the per-file load in `load-one!`; `report/batch` around one reload |
| `dev/dev/editor.clj` | a `"point"` message: the path confined by `resolve-src` as for `"open"`, then `report/pointed!` |
| `static/dev/inspector.js` | Shift+click in inspect mode sends `"point"` instead of `"open"` |

## Run it

```sh
git clone https://github.com/mapidentity/conj-2026 && cd conj-2026
git checkout 78d75fc
git apply ../formwork/examples/loop/conj-2026.patch
clojure -M:dev -e "(user/start!)" -e "@(promise)"      # http://localhost:8080
```

In the browser: Alt+Shift+I turns the inspector on; Shift+click an element. Then, in the agent
(Claude Code with the formwork plugin, Pi with the formwork package, or Qwen Code with formwork's
hooks), in the same project and as the same user: "Make this say …".

Without a browser, `point.mjs` sends what the inspector sends (Node 22 or later):

```sh
node ../formwork/examples/loop/point.mjs ws://127.0.0.1:8080/dev/ws demo/views.clj:19:8
```

`demo/views.clj:19:8` is the NEW badge on a recipe card; the page's `data-src` attributes give
the others.

## What happened in the runs of 2026-12-13

The run environment, the prompts and the full results are in
[docs/loop-design.md §14](../../docs/loop-design.md#14-results). In short: in Claude Code, Pi
and Qwen Code with a local model, the pointer arrived with the prompt; the agent edited the
place it named; the next tool result said whether the watcher loaded that text. With a scripted
model in Pi and Qwen Code, a failed load was reported next to the edit and sent back once at
Stop, and the fix was reported loaded.
