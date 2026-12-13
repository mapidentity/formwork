# formwork in the development loop: where it can lead

Status: **vision, for discussion** (2026-12-13). Nothing here is designed in detail or planned
beyond step 0 (load reports and pointing, released in 0.4.0), which is designed and built on its own:
[loop-design.md](loop-design.md), with its wire format in [loop-protocol.md](loop-protocol.md).
Attaching to the developer's REPL is designed in [nrepl-design.md](nrepl-design.md), not built.
This document says where those steps lead, which scenarios gain, and in what order the pieces
could come.

> **Vision** (a direction, not a claim about what works today): formwork brings AI coding agents
> into Clojure's live development loop, connecting developer intent, source code, runtime state
> and verifiable feedback.
Claims are marked as in [DESIGN.md](DESIGN.md): **[measured]**, **[tested]**, **[read]**,
**[judgment]**, **[hypothesis]**. Most of what follows is judgment and hypothesis. The read facts
are from `mapidentity/conj-2026` (commit 78d75fc) and `mapidentity/parens-to-production`
(commit 409213d).

Scope: the development flow, in which a person works with one or more agents in the person's own
environment. The worker, a model doing a task alone, is a separate setup (DESIGN.md §7, "Two
setups, optimized apart").

## 1. The idea

A developer works with an agent (Claude Code, Pi or another), a browser, an editor and the
running system. Today the person is the only one connected to all four. They look at the page,
find the code, try things in the REPL, and retell all of it to the agent in words. The agent edits
files without knowing whether the change loaded, what the page now shows, or which data the
person was looking at.

The aim is one loop in which every party can point at the same things, and each hears what
concerns it when it can act on it.

That does not mean a hub that owns the loop. The browser, the editor and the running system stay
the person's and the project's. Each party keeps its own tools and looks the shared addresses up
with them. formwork's part is the agent's end: it brings signals into the agent's turn and
carries the agent's pointers out.

## 2. Why Clojure makes this reachable

### Shared addresses

| what | its address | looked up by | exists in |
|---|---|---|---|
| a place in the code | `file:line:col`; tools.reader keeps it on every Hiccup vector | editor, agent | both projects |
| a function | `"ns/fn"`, the var in the running process | REPL, tracer, the page (`data-myapp-name`) | both projects |
| one call of it | trace id and instance ("card 3 of 8") | the ClojureStorm recording | parens-to-production |
| the data it read | entity id at a basis-t | Datomic `as-of` and `history` | parens-to-production |
| a value | the value itself | anyone; `=` compares two | everywhere |

parens-to-production joins the first four through one string, `"ns/fn"`, which its chapter 17
calls "the welded coordinate" **[read]**.

### What is rare

No single piece is unique. Smalltalk images had live objects and inspectors. JavaScript tooling
stamps source locations on components. Record-and-replay debuggers exist. Some SQL databases keep
temporal tables. What is rare is all of them in one live process, speaking plain data
**[judgment]**:
- **Values do not change.** A recorded argument, a pointer or a value sent to the agent stays
  true. Holding it is cheap, and comparing before with after is `=`, not a reconstruction.
- **The database is a value.** `as-of` gives the database a page was rendered from. `d/with`
  gives the database as it would be if a transaction happened, and writes nothing.
  parens-to-production calls "pure functions from a db value to HTML" "the whole architecture of
  this application" (chapter 22) **[read]**.
- **Code is data with positions.** The reader can keep positions on every literal, and the
  compiler can be swapped, in development only, for one that records every expression
  (ClojureStorm).
- **The REPL connects the tools.** The watcher, the tracer and the inspector are namespaces in
  one process, so connecting them is a function call. That is why reporting a load takes three
  lines in both projects (loop-design.md; the patch for conj-2026 is in `examples/loop`).

### Why it matters more with an agent

An agent cannot see the screen, works in turns, and guesses where it lacks facts. Each shared
address turns a guess into a lookup **[judgment]**. Two measurements point the same way:
- Left to ask, agents rarely did. In the research, 21 of 667 evaluations (3%) were explicit
  reloads, while 81 ran right after an automatic reload, 78 of them unasked (nrepl-design.md,
  Appendix B) **[measured]**.
- Pushed facts help. With clj-kondo's findings and repairs pushed after each edit, a team's
  worker hit 1 reader error over seven tasks, against 11 and 21 in the setups without formwork
  (DESIGN.md §7) **[measured, by that team]**. That is for static facts; whether runtime facts
  help as much is the **[hypothesis]** this document builds on.

## 3. Scenarios that gain

Each scenario says what happens, what it saves, and what it needs: **exists** (in one of the two
projects), **designed** (loop-design.md, built as step 0; nrepl-design.md, not built) or
**new**.

### 3.1 "Less padding here": shaping the page together

UI work. The person points at an element, and the pointer carries its `file:line:col`. They say
"less padding". The agent edits that literal; the project's watcher loads it, and the page is
morphed in place, keeping its state (parens-to-production morphs view edits **[read]**). The load
report tells the agent the edit is live, or why it is not. The person reacts, and the next round
starts.

- **Saves:** the person's describing and the agent's searching. Each round is a click and a
  sentence.
- **Needs:** pointing and load reports (designed); live reload (exists).

### 3.2 "Why does it show this?": a wrong value on the page

A recipe card shows a stale title. The person Alt+clicks it. parens-to-production's flow names
that card's call, its path from the handler, the reads whose results held its entity (with their
basis-t), and the entity id **[read]**. The person sends that to the agent. In its own namespace
the agent queries the entity's history and the database as of the page's basis-t: the database
the person saw, not today's. It finds the write that set the title, and fixes the code.

- **Saves:** reproducing the state. The agent sees the data the person saw.
- **Needs:** the flow (exists); pointing (designed); evaluating in the developer's REPL at the
  `:none` level (designed).

### 3.3 "It broke when I clicked": from a recorded failure to a test

A request fails. parens-to-production keeps the recording of the last failed request and offers
it on the next page **[read]**. The person sends it to the agent. The agent reads the call that
threw and the values it was given, which the recording holds (`/dev/__value`). Because those
values are immutable data, they are a ready-made reproduction: the agent calls the function with
them in its own namespace, writes a failing test from them, then fixes the code.

- **Saves:** clicking again and guessing inputs. It leaves a regression test behind.
- **Needs:** the recording (exists); pointing (designed). New: turning recorded arguments into
  test data. A database argument cannot be printed; the test needs its basis-t and the seed
  instead.
- **Care:** the arguments can hold user data, and they reach the model's provider.

### 3.4 "Did it load cleanly?": warnings with the load report

The agent's edit loads, but with reflection warnings. In parens-to-production these fail the
strict build gate later, "the one people forget"; 26 of its 28 source namespaces set
`*warn-on-reflection*` **[read]**. During development the warnings go to the output of the
developer's process, where the agent does not look **[judgment]**. If the project's loader
reports them with the load, formwork shows them next to the edit, like clj-kondo's findings.

- **Saves:** a failed gate at the end, and the turns to trace it back.
- **Needs:** new: a ready-made `report/load!` that wraps the project's own load call and reports
  success, failure and the warnings printed during it (§4).

### 3.5 "What did my change do to the page?": runtime findings

The agent's change runs one query per card. parens-to-production's tracer flags any query form
that ran twice or more in one request; it found a real one (the admin pages looked a user up
twice per request) **[read]**. After the agent's edit, the person's page reloads or morphs on its
own, and that render is recorded **[read]**. If the project's tracer compares it with the page's
previous render and reports what changed (new repeated queries, new exceptions, many more
frames), formwork delivers that next to the edit, like a lint finding.

- **Saves:** regressions in speed and behavior, found at the edit rather than in review.
- **Needs:** the tracer (exists); a comparison and a report call in the project (new); delivery
  (designed). It works when the person has the page open. It uses the person's own reload and
  sends no request of the agent's.

### 3.6 "Read what ran": the smallest slice of code

To change a page's behavior in an unfamiliar code base, an agent reads files until it finds the
path. If the pointer carries the trace id, the trace lists the functions that actually ran, with
their source (`/dev/__trace`, `/dev/__source`) **[read]**. The agent reads those and little else.

- **Saves:** reading. The trace is the slice of the code base that matters for this behavior
  **[hypothesis]**: measurable as tokens and turns until the first edit at the right place.
- **Needs:** the recording (exists); pointing (designed).

### 3.7 "What would this look like?": speculative changes

A schema accretion, a data migration, or a change to how data is written. The agent applies the
transaction to the developer's database value with `d/with`, runs the queries and renders the
page against the result, and shows the person. parens-to-production's live preview does this for
one recipe **[read]**. Nothing is transacted until the person does it.

- **Saves:** trying migrations on throwaway databases. The person sees the effect on their own
  development data before anything changes.
- **Needs:** evaluating at the `:none` level (designed). New: a development function in the
  project that renders a page against a given database value. That function is the enabler for
  3.7, 3.8 and 3.9 (§4).

### 3.8 "Show me": proposals the person can run

The agent proposes a change to a view. Views are functions from values to Hiccup, so the agent
can define its version in its own namespace and render both against the same data, side by side,
without touching the running page. The person compares them, then the agent edits the file.

- **Saves:** reading a diff to imagine a page.
- **Needs:** evaluating at the `:none` level (designed); a place to show the two (a development
  route of the project, or a file the person opens).

### 3.9 "Prove it": claims with receipts

The agent says "fixed". It renders the request the person pointed at, before and after the
change, against the same basis-t, and compares the two recordings or the two Hiccup trees: "card
3's title now comes from the fork's own pull". Its final message cites trace ids the person can
open in the overlay. parens-to-production's rule for claims, "drilled or not claimed", then holds
for the agent too.

- **Saves:** the person's checking. The claim carries its evidence.
- **Needs:** the render function (3.7); the recording (exists). New: at Stop, formwork can hand
  the agent the loop's events since the task began (edits, loads, pointers), so that it cites
  what happened rather than what it remembers.

### 3.10 "Explain this": learning a code base by clicking

The person does not know the code yet. They point and ask. The agent answers with the call path,
the queries and the data that made the element, which the person can check, rather than with a
guess from file names.

- **Needs:** pointing (designed); the flow (exists).

### 3.11 "Where else does this show?": impact before a change

The agent is about to change a shared view function. conj-2026's inspector indexes every call to
a view function in its view namespaces **[read]**, and clj-kondo's analysis gives the other
callers. The agent
names the pages that will change, with links, before it edits.

- **Needs:** the index (exists); new: making it readable to the agent (a report, or a read in
  the developer's REPL).

## 4. Ideas that raise both sides

These cut across the scenarios **[judgment]**.

1. **A shared vocabulary for addresses.** A few optional EDN keys that any tool can write and any
   agent's tool can look up:

   ```clojure
   {:loc   {:file "src/demo/views.clj" :line 12 :col 5}
    :var   "demo.views/recipe-card"
    :trace {:id "…" :instance 3}
    :db    {:basis-t 1031 :eid 17592186045442}}
   ```

   Then pointers from any project's inspector, tracer or editor mean the same thing to any agent,
   and `formwork-report` writes them. This is a small specification, not a framework.
2. **`report/load!`:** one call around the project's own load, reporting success, failure and the
   warnings printed during it. The loader stays the project's; integrating takes one line.
3. **A function that renders a page against a database value,** in the project's development code.
   It turns the recording and Datomic into previews (3.7), side-by-side proposals (3.8) and
   receipts (3.9). It is a pattern to recommend, not a formwork feature; parens-to-production
   already has the parts.
4. **Runtime findings in the report file.** The project's tracer (3.5), a test watcher such as
   kaocha, or the development error log writes findings next to the load reports. formwork
   delivers them like lint findings, so it need not run tests or analyses the project already
   runs.
5. **Follow modes, switched on by the person.** The browser highlights what the agent is working
   on (conj-2026's code-to-element direction already exists **[read]**), or the editor opens the
   agent's current place. Off by default; only then does formwork send pointers out to the
   project's relay.
6. **The loop's log.** The report file plus formwork's record of edits is a timeline: what
   changed, what loaded, what the person pointed at. `formwork doctor` (or a page) shows it. A
   person back from a break, or a second agent joining, reads it.
7. **An agent role on the project's development socket.** Both projects' relays address messages
   by role, browser or editor **[read]**. An `agent` role whose messages wait for the agent's next
   turn is the socket form of the report file, for projects that have such a relay.

## 5. Guardrails

- **Shared, not centralized.** No hub, server or browser extension of formwork's own. Each party
  keeps its tools.
- **Only the person starts a turn.** Nothing wakes the agent. Follow modes and anything else that
  pushes into the person's tools are switched on by the person.
- **Page content is input to the model.** A pointer that carries an element's text carries what
  the application's users wrote (recipe titles, descriptions): a route for prompt injection.
  Pointers carry addresses by default; text and values are added on request, bounded, and shown
  as data.
- **What the agent sees goes to the model's provider.** Development data only. `d/history`
  exposes all past data. Never a copy of production.
- **The person's tools hold state the agent can disturb.** In parens-to-production, a page the
  agent fetches evicts the person's recorded visit, and the agent's evaluations share a 2 GB heap
  **[read]** (nrepl-design.md §5).
- **Bounded everywhere.** Recordings (the tracer once grew to about 30 GB when recording stayed on
  **[read]**), pointers, reports and tokens.
- **The worker stays out,** and so does production. parens-to-production's bar for its
  development tools, "structurally absent" from production **[read]**, holds for all of this.

## 6. Order of work

**[judgment]** Each step is useful on its own and needs only the steps before it.

| step | what | needs | measured by |
|---|---|---|---|
| 0 | load reports and pointing | released in 0.4.0, experimental (loop-design.md) | the conj-2026 runs of loop-design.md §14; the experiments of loop-research-plan.md (arm B, pointing) |
| 1 | `report/load!` with warnings; the address vocabulary for pointers | the library | warnings left at finish, with and without |
| 2 | evaluating in the developer's REPL at the `:none` level | nrepl-design.md §10, steps 1–8 | arms C and D of loop-research-plan.md |
| 3 | runtime findings from the project's tracer | project code; delivery from step 0 | repeated queries and exceptions left at finish |
| 4 | rendering against a database value: previews, proposals, receipts | project code; step 2 | field reports; the person's time per change |
| 5 | follow modes; the loop's log | settings the person switches on | field reports |

## 7. Not goals

- formwork running a server, hub or browser extension of its own.
- The agent acting on what the person does without being asked.
- Recording that stays on.
- The agent writing to the developer's database, or transacting for the person.
- Anything in production.
