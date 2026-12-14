# Attached evaluation: the vertical slice

The slice is a wrong value in the running application, investigated by an agent that can look
inside that process. It ran with real agents on two projects: conj-2026 (78d75fc) and
parens-to-production (409213d), each with its live-loop adaptation from
[../loop/](../loop/README.md). Neither upstream was changed.

There were two rounds of runs:
- the runs below, on the `nrepl-attach` branch, before the release decisions (R0c in
  [../../docs/nrepl-design.md](../../docs/nrepl-design.md));
- the final runs with the 0.5.0 release candidate ([at the end](#the-final-runs-050)).

| | |
|---|---|
| formwork | the `nrepl-attach` branch, from a local copy |
| agents | Claude Code 2.1.346 with formwork's hooks and `formwork mcp --tools attached-eval`; Pi 1.9.1 with formwork's extension and `FORMWORK_TOOLS="eval attached-eval"` |
| model | the local Qwen model, in both harnesses |
| applications | conj-2026 under its own `:dev:nrepl` aliases (nREPL 1.5.1, cider-nrepl 0.58.0); parens-to-production under `:dev:repl` (the same versions, port 7888, with its interactive REPL in the developer's terminal) |
| users | the application, the agents and `formwork attach` ran as one unprivileged user |

**Who did what.** The models acted on their own. The developer's part was scripted:
- the edit to the application;
- the pointer. In the first round it was the inspector's own WebSocket message, sent by
  [point.mjs](../loop/point.mjs). In the final runs it was a Shift+click in a headless
  browser (Playwright), in the application's own inspector;
- the prompts, sent into the harnesses' terminals;
- `formwork attach`, answered in a real terminal (tmux);
- the answers to Claude Code's permission prompts and Pi's dialog.

No person typed during these runs: they are programmatically driven demonstrations, not
development sessions.

## The slice on conj-2026

[conj-2026-slice.patch](conj-2026-slice.patch), applied after the loop patch, gives the filter
bar a count per tag. The counts are computed on the first request and kept in a `defonce` atom,
as a cache often starts.

1. The application runs; the developer's own nREPL client started it (`(user/start!)`).
2. The developer adds the tag "spicy" to a recipe. The watcher reloads `demo.main`; the grid
   shows three spicy recipes, the filter bar still says 2.
3. The developer attaches the process (`formwork attach`, in a terminal), admits the Claude Code
   session, points at the count and asks why it is wrong.
4. The agent read the source. It then evaluated in the process
   (`{:cached @demo.main/tag-counts :fresh (frequencies …)}`): `"spicy" 2` cached, against
   `"spicy" 3` from the live data. This is a fact of the running process that the source does
   not show.
5. It replaced the cache with a count per request. The watcher loaded the edit; the next
   evaluation's label said "after its load of src/demo/main.clj (your edit, loaded 07:32:43)".
6. It checked again in the process and over HTTP: `spicy 3`. It also noted that the old atom
   still exists in the process, unused, and left the developer's process alone instead of
   cleaning it up.

formwork's log holds nine evaluations of that turn, metadata only. Claude Code asked the
developer before each of them (its own permission prompt, on top of formwork's admission).

## Further scenarios (all with real models)

| scenario | what happened |
|---|---|
| unauthorized | a second Claude Code session, not admitted: "this agent session is not admitted"; the agent asked the developer to run `formwork attach --admit`, and did nothing else |
| explicit selection | `formwork attach` listed four sessions; the developer admitted one, later another with `--admit` |
| Pi's dialog | first call of a Pi session: Pi asked, with the runtime, pid, endpoint and expiry. Yes admitted it (`:via :pi-confirm`); later calls did not ask. In a new session, "No" ended it: the agent answered from the source instead and did not retry |
| refusals | `(ns demo.main :reload)` from Pi's model was refused before anything was sent |
| two agents | two admitted Claude Code sessions sent a 4-second evaluation at the same moment: both completed, one after the other (the second started 0.1 s after the first ended) |
| restart | the developer restarted the JVM. The admitted session was refused ("no runtime is attached"), and the agent asked for a new attach. After `formwork attach` of the new process, it evaluated again |
| failures | syntax errors and a `ClassCastException` came back as outcome *exception*; the agent corrected its code |
| deadline | `(Thread/sleep 20000)` with a 3-second deadline: *interrupted*, with the warning that this does not show the code stopped. The next call was refused until `formwork attach --ack`; the agent did not retry |
| live data (parens-to-production) | "how many recipes are in the database": the agent used the application's own functions against its in-memory Datomic, 8 recipes, 4 users, and checked the result over HTTP |
| the developer's state | after the agents' calls, the developer's own sessions were the only ones open. Their definitions (`user/mine`, `user/my-note`), their namespace and the application's server were untouched |
| an agent's shell posing as a session | from inside Pi (`!`), `formwork attached-eval` without the Pi process's key, with the `exec` trick, and after a forged SessionStart were all refused |

What these runs show: the mechanism works end to end with real harnesses and models, and its
refusals hold where tested. They do not show that agents become more accurate or developers
faster with it; that is the research plan's question
([../../docs/loop-research-plan.md](../../docs/loop-research-plan.md)).

## The final runs (0.5.0)

The 0.5.0 release candidate, on 2026-12-14, with the same harnesses, model, applications and
user.

**Claude Code on conj-2026** (the slice patch above, nREPL 1.5.1 with cider-nrepl):
1. The application ran, and the developer's own nREPL client started its reporting. The
   developer added "spicy" to a third recipe; the watcher reloaded `demo.main`. The grid
   filtered by "spicy" showed three recipes, and the filter bar still said 2.
2. `formwork attach` in a terminal, admitting the Claude Code session (one of three listed).
3. In a headless browser, a Shift+click on the "spicy" count. The application's toast:
   "pointed out to claude-code". The agent's next prompt carried the place:
   `src/demo/views.clj:47:49, inside (defn filter-bar …)`.
4. The agent evaluated in the process: `@#'demo.main/tag-counts` held `"spicy" 2`, against
   `"spicy" 3` from the live data. It removed the cache. The hook reported "The project's
   running application ("dev.watcher", pid …) loaded src/demo/main.clj as you left it".
5. It evaluated again: the label said "after its load of src/demo/main.clj (your edit,
   loaded 09:09:12)", and `(demo.main/counts)` gave `"spicy" 3`. It also checked the page
   over HTTP. Three evaluations, 131–132 ms each; Claude Code asked before each one (seven
   permission prompts in the turn).

**Pi on parens-to-production** (its interactive REPL on port 7888):
1. `formwork attach` in a terminal, admitting no session.
2. A Shift+click on the "Recipes" heading in the browser. The toast: "pointed out to pi ·
   01a273d1". The prompt asked for the number of recipes in the heading.
3. At the first call, Pi's dialog showed the project, runtime and pid, the endpoint, the
   session, the scope and expiry, the live state and side effects, and what "No" means. Yes
   admitted the session (`pi-confirm`).
4. Five calls failed with exceptions while the agent found the database functions, then
   `{:total-recipes 8}`. It edited a handler and a view; both loads were reported.
5. Its next evaluations carried "after its load of src/myapp/web/handler.clj (your edit,
   loaded 09:12:00); after its load of src/myapp/web/views.clj (your edit, loaded 09:12:02)".
   One of them called `slurp` on a body that was already a string. Its exception message
   contained the page, and was cut at 12,000 characters. The agent read the new heading out of
   that message. Over HTTP the page said "Recipes (8)".

Then, in the same Pi session:

| what | result |
|---|---|
| the model asked to send `(def formwork-probe 1) (+ 1 2` unchanged | refused: "the code does not read as Clojure, so none of it was sent: unbalanced delimiters: EOF while reading, expected ) to match ( at [1,24]"; no log entry; `formwork-probe` defined in no namespace |
| the agent's shell (`!`), posing as the session: no key, `exec`, a forged SessionStart | refused: "does not come from the session's own Pi extension" |
| the shell's own made-up session, answering the dialog itself | refused: "Pi is not running in a terminal" |
| `formwork attach --to RUNTIME`, `--hours 4`, `--admit`, `--status` | as documented; the grant ran until 13:15 |
| a scripted answer that admitted the shell's made-up session by mistake | it let the shell evaluate nothing: a call from another process was refused, and re-registering ended the admission (attach.md, "Admit only sessions you recognise") |
| `(Thread/sleep 20000)` with a 3-second timeout | *interrupted* after 3,220 ms, with "That does not show that the code stopped"; the next call was refused until `formwork attach --ack`, then `=> 3` |
| `formwork attach --off`, then a call | "no runtime is attached to this project" |

After the runs, both sources were restored with git and the grants revoked.

