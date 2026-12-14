# Attached evaluation: the vertical slice

The slice is a wrong value in the running application, investigated by an agent that can look
inside that process. It ran with real agents on two projects: conj-2026 (78d75fc) and
parens-to-production (409213d), each with its live-loop adaptation from
[../loop/](../loop/README.md). Neither upstream was changed.

| | |
|---|---|
| formwork | the `nrepl-attach` branch (0.5.0, unreleased), from a local copy |
| agents | Claude Code 2.1.346 with formwork's hooks and `formwork mcp --tools attached-eval`; Pi 1.9.1 with formwork's extension and `FORMWORK_TOOLS="eval attached-eval"` |
| model | the local Qwen model, in both harnesses |
| applications | conj-2026 under its own `:dev:nrepl` aliases (nREPL 1.5.1, cider-nrepl 0.58.0); parens-to-production under `:dev:repl` (the same versions, port 7888, with its interactive REPL in the developer's terminal) |
| users | the application, the agents and `formwork attach` ran as one unprivileged user |

**Who did what.** The models acted on their own. The developer's part was scripted:
- the edit to the application;
- the pointer: the inspector's own WebSocket message, sent by [point.mjs](../loop/point.mjs), not
  a browser click;
- the prompts, sent into the harnesses' terminals;
- `formwork attach`, answered in a real terminal (tmux);
- the answers to Claude Code's permission prompts and Pi's dialog.

No person typed during these runs.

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
