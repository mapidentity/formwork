# The live loop, end to end: local patches for two projects

Examples, not part of formwork, for [conj-2026](#conj-2026) and
[parens-to-production](#parens-to-production). Each is a small dev-only change to the project's
own watcher and inspector; neither is proposed upstream.

## Prerequisites, and what was substituted

| needed for | what | in the runs of 2026-12-13 |
|---|---|---|
| both projects | a JDK and the Clojure CLI; the `:dev` alias of each project | Java 25, Clojure CLI 1.12.8.1686 |
| both projects | formwork installed for the agent: the Claude Code plugin, the Pi package, or Qwen Code with formwork's hooks; same user and state directory as the application | 0.4.0 candidate, from a local package copy |
| parens-to-production | libvips's command-line tools (`apt install libvips-tools`); Datomic's peer library from Maven (in-memory database, seeded by the `:dev` alias) | installed |
| parens-to-production | the Tailwind CLI (`tailwindcss --watch`, started by the project) | **substituted**: a stand-in on the PATH that keeps running and writes nothing; styles came from the committed stylesheet. Tailwind itself was not exercised |
| the scripted runs (`demo.mjs`, `demo-p2p.mjs`) | Node 22 or later, Playwright and its headless Chromium shell | Node 22.24.0, Playwright with `chromium-headless-shell` |
| real agents | a model for each agent | the local Qwen model, through Claude Code and Pi |

Nothing listed as substituted was validated by these runs.

## The library dependency

The patches add formwork-report to the project's `:dev` alias as `{:local/root
"../formwork/report"}`: a formwork checkout next to the project, which is how the runs were
made and what you have when you apply the patches from a checkout. To use the released library
instead, replace that coordinate with the git dependency of a formwork release
([report/README.md](../../report/README.md#add-it-for-development-only)); to keep using a
checkout of the library over a released one, add an alias with `:override-deps` as shown there.
Either way the library is in the `:dev` alias only: the application's production classpath does
not change.

## conj-2026

An example, not part of formwork: three report calls in a project's own watcher and one new
message type in its inspector, so that an AI coding agent hears whether its edits loaded, and
gets the place the developer Shift+clicked with their next message. With more than one agent
session on the project, the inspector asks which one. See
[docs/loop-design.md](../../docs/loop-design.md).

The project is [conj-2026](https://github.com/mapidentity/conj-2026) (MIT): a small recipe site
with a file watcher and a browser inspector that maps every element to its source position.
The patch is against commit 78d75fc and is not proposed upstream.

| File | Change |
|---|---|
| `deps.edn` | the `:dev` alias adds formwork-report (`:local/root "../formwork/report"`: a formwork checkout next to the project) |
| `dev/dev/watcher.clj` | `report/watching!` when the watcher starts; `report/load!` around the per-file load in `load-one!`; `report/batch` around one reload |
| `dev/dev/editor.clj` | a `"point"` message: the path confined by `resolve-src` as for `"open"`; with more than one agent session (`report/sessions`) a `"choose-session"` answer, else `report/pointed!`, with `:to` when the developer chose |
| `static/dev/inspector.js` | Shift+click in inspect mode sends `"point"` instead of `"open"`; a small chooser of agent sessions (harness, label, id) when the application asks |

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
node ../formwork/examples/loop/point.mjs ws://127.0.0.1:8080/dev/ws demo/ui/views.clj:41:6 [SESSION-ID]
```

`demo/ui/views.clj:41:6` is a recipe card's difficulty dots; the page's `data-src` attributes
give the others. With more than one agent session it lists them and exits 2.

## The scripted run: `demo.mjs`

Drives everything but the models: two checkouts of the patched project (`A`, `B`) as the
developer's applications, a headless browser doing the developer's Shift+clicks and choices in
the inspector, and formwork's hooks called as Claude Code, Qwen Code and Pi call them, for agent
sessions whose edits are scripted. It uses a state directory of its own and restores the edited
file at the end.

```sh
npm install playwright && npx playwright install --only-shell chromium
NODE_PATH=$PWD/node_modules node ../formwork/examples/loop/demo.mjs ../formwork/bin/formwork ../conj-a ../conj-b
```

What it checks, in order (each an assertion; the run of 2026-12-13 passed all of them; results
in [loop-design.md §14](../../docs/loop-design.md#14-results)):
1. No agent session yet: the inspector says "waiting for an agent session"; the first session
   to get a message receives the pointer.
2. Two sessions (Claude Code, Pi): Shift+click shows a chooser; the chosen session alone gets the
   pointer.
3. A pointer without a choice (a REPL call) with two sessions: no agent gets it; the developer is
   told in the harness (`systemMessage`).
4. The chosen agent's edit loads; a broken edit fails with the compiler's message and Stop keeps
   it working; the fix (back to the earlier text) is reported loaded.
5. The developer edits the same file after the agent: "changed after your last edit"; the load
   of the developer's text is not reported as the agent's.
6. The application stops, the agent edits, the application starts again: no "loaded" claim, and
   then "started watching after your last edit … not known"; the next edit loads.
7. A second process of the same project: each reports its own load.
8. Another application (`B`): its pointer and its loads reach only the session working there.
9. The Pi session ends: the inspector points at the one that is left, without asking.

## What happened in the runs of 2026-12-13

The run environment, the prompts and the full results are in
[docs/loop-design.md §14](../../docs/loop-design.md#14-results). In short: in Claude Code, Pi
and Qwen Code with a local model, the pointer arrived with the prompt; the agent edited the
place it named; the next tool result said whether the watcher loaded that text. With a scripted
model in Pi and Qwen Code, a failed load was reported next to the edit and sent back once at
Stop, and the fix was reported loaded.

## parens-to-production

[parens-to-production](https://github.com/mapidentity/parens-to-production) (MIT) is a larger
application (Datomic, http-kit, reitit, Tailwind) with its own hot reload (`dev/hot_reload.clj`:
a NIO watcher, view namespaces loaded through tools.reader for element-level source positions,
the rest through `load-file`), a dev WebSocket relay (`dev/dev_reload.clj`) and an inspector
overlay (`src/myapp/web/inspector.js`) whose click opens the source in the editor.
`parens-to-production.patch` is against commit 409213d:

| File | Change |
|---|---|
| `deps.edn` | the `:dev` alias adds formwork-report (`:local/root "../formwork/report"`) |
| `dev/hot_reload.clj` | `report/watching!` when the file watcher starts; `report/load!` around the project's own load of a changed file (the tools.reader path for views, `load-file` for the rest), so what is recorded is exactly what the project did |
| `dev/dev_reload.clj` | a `"point"` message: the path confined by the relay's `resolve-source-file`, as for `"open"`; with more than one agent session a `"choose-session"` answer, else `report/pointed!` |
| `src/myapp/web/inspector.js` | in inspect mode Shift+click points instead of opening; a chooser of agent sessions |

It needs libvips's tools and starts the Tailwind CLI (see the prerequisites above; the runs used
a stand-in for Tailwind).

```sh
git clone https://github.com/mapidentity/parens-to-production && cd parens-to-production
git checkout 409213d
git apply ../formwork/examples/loop/parens-to-production.patch
clojure -M:dev -e "(user/start!)" -e "@(promise)"      # http://localhost:3000
```

Alt+Shift+I turns the overlay on; Shift+click points. `demo-p2p.mjs` checks it with the
application running (its state directory shared through `FORMWORK_STATE_DIR`): pointing with no
agent, with a choice of two; an edit of a view namespace loaded through the project's tools.reader
path and visible in the page; a failed load with the compiler's message, Stop, the fix; an edit
of a namespace that is not a view; the developer's own edit after the agent's. The run of
2026-12-13 passed all of them.

## What these do not show

- Real models were used once, on conj-2026 (Claude Code and Pi, both open, the developer
  choosing Pi in the browser): only Pi got the pointer, made the change and was told it loaded;
  Claude Code said it had been pointed at nothing and changed nothing. One run, a demonstration,
  not a measurement ([loop-design.md §14](../../docs/loop-design.md#14-results)).
- Everything else here is scripted: the hooks and the browser are real, the agents' edits are not.
- A load that succeeds says the text compiled and its top-level forms ran in that process. It does
  not say the page now behaves as intended, that definitions removed from the file are gone, or
  that a fresh process would load the project ([loop-design.md §4](../../docs/loop-design.md#4-states)).
