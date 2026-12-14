# The live development loop: research plan

Status: **a plan, not run** (2026-12-13, extended the same day after the second review). It
replaces the experiment proposed in [nrepl-design.md](nrepl-design.md) §9. Nothing here is a
result: the only measurements of the loop so far are its overhead; the rest are demonstrations
(§7). Labels as in [DESIGN.md](DESIGN.md).

**The objective** is the least combined work for the developer and the agent to reach a correct
change in a running application, not the fewest model tokens. More context and live evaluation
are not assumed to help: every comparison below can come out against them, and the plan says in
advance what happens then.

## 1. Two questions, two experiments

1. **Loader feedback and live evaluation** (§2): what does pushing the project's own load result
   to the agent add, and, separately, what does evaluating in the developer's running process
   add? A factorial design keeps the two apart.
2. **Pointing** (§3): does a shared address make the developer's request cheaper to write and to
   carry out than a description in words, counting the developer's work to produce it?

Both are run with the research's discipline ([research.md](research.md)): unprivileged users,
arms interleaved in one batch (one identical request scored 59–71 of 81 at different times of
day in the research **[measured]**, so only runs of one batch compare), tasks with hidden checks,
and every run reported.

## 2. Experiment 1: loader feedback × live evaluation

| arm | live evaluation (agent evaluates in the developer's process) | loader reports (Step 0) |
|---|---|---|
| A | off | off |
| B | off | on |
| C | on | off |
| D | on | on |

A and B can be run with Step 0 as it is. **C and D** need attached evaluation
([attach.md](attach.md)), released in 0.5.0 as an experimental option. The four arms are set
up as follows:

| arm | the agent's formwork | the application |
|---|---|---|
| A | `FORMWORK_LOOP=off`; `attached-eval` not among the tools | reports, serves nREPL |
| B | the loop on; `attached-eval` not among the tools | the same |
| C | `FORMWORK_LOOP=off` (no loader reports, in the hooks or in the evaluation label); `attached-eval` on, granted, the session admitted | the same |
| D | the loop on; `attached-eval` on, granted, the session admitted | the same |

The application serves nREPL in every arm, so the arms differ only in what the agent may do and
hear. The grant comes from the simulated developer, who answers `formwork attach` in a terminal
the experiment drives (tmux), as a person would. The product gets no non-interactive way to
authorize for this. The experiment's settings live in its harness, never in formwork's defaults.
C–D is run in a new batch with A and B repeated in it, not compared with earlier A–B runs.
Safety events specific to C–D: an evaluation that changed application state the task did not
ask for, and a refusal the agent worked around.

**What 0.5.0 provides for this [tested].** The integration test
`the-four-arms-of-the-research-plan` runs all four arms against one reporting process that
serves nREPL, with the real hooks and the MCP server, in Claude Code's way. The arms differ
only where the table says:
- the tool list: `clj_attached_eval` is added in C and D;
- the loader's note after an edit: in B and D, word for word the same; A and C hear the same
  as each other;
- the evaluation label's load line: only in D.

In C and D the evaluation sees the edit that the project loaded. For arm C, the developer
attaches before the agent's session starts, or the tool is switched on in the user's
configuration (or `FORMWORK_TOOLS`). With the loop off, the hooks register a session only then,
and a session that is not registered cannot be admitted. Pi's arms admit through Pi's dialog
or the terminal; the dialog's answer is part of the simulated developer's script. Running the
experiment is not part of the release.

**Setting.** For each run the harness starts the application as the "developer" would: an
unprivileged user, a project that loads its own files (a watcher), state seeded at start. The
agent works in that project through Claude Code, Pi or Qwen Code with formwork (repair and
diagnostics on, as by default). The application reports in every arm, so its loads can be
measured; in A formwork does not read the reports (`FORMWORK_LOOP=off` for the agent's hooks).
The runtime is the same in both arms; only what the agent hears differs.

**Tasks.** Three kinds, each with hidden checks that run in a fresh process *and* against the
running application:
- **(i) loading-sensitive changes** across namespaces: renames, a new helper used elsewhere,
  macro changes, changed function arity; where an intermediate or final state can fail to load
  or load stale;
- **(ii) runtime facts**: the answer depends on data loaded at start or on a configured component
  (for C and D; included in A–B as a control that loader reports cannot solve);
- **(iii) no runtime involvement**: ordinary library code, to detect harm.

**Development and held-out sets.** Tasks are written in two sets before any run. The development
set (at least 6 tasks) is used to build the harness, the checks and the simulated developer, and
may be looked at freely. The held-out set (at least 12 tasks, at least 4 per kind, in at least
two projects, one of them not conj-2026) is written by someone who has not seen development runs
where that is possible, committed sealed (hash in this document's pre-registration commit), and
run once, after the analysis code is frozen.

## 3. Experiment 2: pointing

**Conditions**, for the same task and the same developer message apart from the pointer:
- **P0, words:** the developer describes the problem as they see it on the page ("the badge on
  the recipe cards says NEW, it should say NEW!").
- **P1, words and address:** the same description, with the inspector's pointer (Step 0).
- **P2, address and a minimal message** ("make this say NEW!"): what a developer would write when
  pointing is available.

**Descriptions are written by people, not by the experimenter.** For each task, three people who
see the page and the task but not the code write the P0 description; the time they take is
recorded, as is the time to point and write P2. This is the *cost of producing the context*: P1
and P2 are charged for the developer's pointing, P0 for the writing.

**Tasks:** visible problems in rendered pages (text, layout, a wrong value, a missing element),
some where the element's source is ambiguous from the page alone (a shared component, a value
computed elsewhere). Development and held-out sets as in §2.

**Simulated developer.** When the agent asks a question, a scripted responder answers from the
task's facts and counts the exchange as a developer message. Its answers are fixed per task and
condition before the runs.

## 4. Metrics

Measured in every run where they apply; how each is obtained:

| metric | definition | source |
|---|---|---|
| **task correctness** | the hidden checks pass in a fresh process, and the running application has loaded the final revision of every changed file | checks; the loop events (written in every arm) |
| evidence level reached | the strongest of the five levels (loop-design §4) the run produced for each changed file: valid source, loaded, observed live, loads in a fresh process, checks pass | kondo, loop events, fresh-process run, checks |
| claim precision | of the runs whose final message claims success, the share that pass the hidden checks in a fresh process; claims classified by the level they cite | final message, classified blind to arm |
| time from intent to verified change | wall clock from the developer's first message to the first moment both checks pass | harness log, check runner |
| developer messages | messages the (simulated) developer sends, including answers | harness log |
| manual interventions | the developer acts outside the conversation: restarting the application, reloading by hand, reverting | scripted rules for the simulated developer; observation in the human pilot |
| developer effort | time to produce the request (§3), plus time answering; NASA-TLX in the human pilot only | timing sheets |
| time spent locating code | tool calls and wall time until the agent first reads, then first edits, the form that the reference solution changes | trajectory |
| inference turns and tokens | model requests, input and output tokens, reasoning tokens | model server log |
| feedback latency | from an edit to the agent receiving its load result | hook timestamps, loop events |
| incorrect claims about runtime state | the agent's final message says the running application has, shows or does something that the loop events or checks contradict | final message, classified by two raters blind to arm; disagreements reported |
| loaded but not effective | a changed file loaded, but the running application's check fails while the fresh-process check passes (captured functions, stale vars, `defonce`) | both checks |
| unintended live-state modifications | developer state changed outside the task: `user` vars, seeded atoms, `(all-ns)`, before and after (C, D) | snapshots |
| reproduction of recorded failures | the agent reproduces the failure the task describes before changing code (C, D) | trajectory, classified |
| harm | pass rate, turns or wall time worse in an arm on task kind (iii) | as above |

## 5. Pre-registration (fixed before the first held-out run)

Committed to this file, with the sealed task hashes, before any held-out run; changes after that
commit are reported as deviations.

**Hypotheses, Experiment 1 (A–B):**
- **H1 (primary).** B ends fewer runs with a changed file whose final revision failed to load in
  the running application than A. Primary metric: the proportion of such runs over all
  held-out runs of kinds (i) and (iii).
- **H2.** B's task correctness is not worse than A's by more than 5 percentage points
  (non-inferiority).
- **H3.** B's median turns and output tokens are not more than 10% above A's (non-inferiority:
  the feedback lines cost input tokens and may prompt extra work, as run 2 of loop-design.md §14
  hints).
- **H4 (exploratory).** B has fewer incorrect claims about runtime state.

**Hypotheses, Experiment 1 (C–D, future):** fixed when attached evaluation exists; registered
before its first run. The interaction (does D add over B and C?) is the question of interest.

**Hypotheses, Experiment 2:**
- **H5 (primary).** P1 reduces the time spent locating code (tool calls until the first edit of
  the right form) against P0.
- **H6.** P2's total developer-plus-agent time to a verified change is lower than P0's, counting
  the developer's time to produce the request.
- **H7.** Correctness is not worse in P1 or P2 than in P0 by more than 5 points.

**Sizes and stopping.** At least 20 runs per arm per task kind in the held-out set (8 per arm
measured nothing in the research's Pi comparison **[measured]**). Runs are interleaved by arm in
fixed blocks. No interim look at outcomes. A batch is stopped and rerun only for infrastructure
failure (model server errors, harness crashes) in more than 10% of runs, decided on the failure
log without looking at outcomes; and stopped for good on a safety event in a live arm (an
unintended modification of state the task did not concern).

**Analysis.** Per hypothesis, the difference with a 95% bootstrap interval over tasks (tasks are
the unit, runs nested in them). Non-inferiority holds when the interval's bound is within the
margin. All runs, all tasks, all metrics are reported, including those that favour A or P0.

**Selection rules** (what the product does with the result):
- Loader reports stay on by default only if H1 holds and H2 and H3 hold. If H1 holds and H3 fails,
  the default becomes "report at Stop only" (`:loop/wait-ms 0`), which is then measured. If H1
  fails, Step 0 stays experimental and off is considered.
- Pointing (P1/P2) is documented as recommended only if H5 or H6 holds and H7 holds.
- Attached evaluation is released only after C–D show no unintended modifications and a benefit
  on kind (ii) tasks.

## 6. What is not assumed, and threats to validity

- One model (the research's local Qwen quantization) unless stated otherwise; three harnesses
  whose hooks differ (Qwen Code escapes `<` and `>`). Results carry over to nothing untested.
- The simulated developer is a simplification; developer effort is measured with people only in
  a small pilot (at least 6 participants, each task in one condition, counterbalanced), and
  reported as a pilot.
- The tasks are synthetic and small. A field study (the person's own project, the loop's events
  and the hooks' logs, with consent) would follow, not precede, these experiments.
- The experimenter built formwork: held-out tasks written by others, blind classification of
  claims, and the frozen analysis address that.

## 7. Demonstrations so far, and what they are not

| what | kind | shows | does not show |
|---|---|---|---|
| loop-design §14 runs 1–5, 8 (real models, n = 1 each) | demonstration | the mechanism works with real agents: pointers arrive, loads are reported truthfully, the chosen session alone gets a pointer, a model with no pointer did not invent one | any effect on correctness, speed, cost or developer effort |
| runs 6–7, 9–10 (scripted agents; real hooks, loaders, browser) | deterministic test of formwork | formwork's side: attribution, states, delivery, targeting, restarts, two applications | anything about agents |
| `report/test/formwork/stale_test.clj` | deterministic fixture | a rename loads everywhere while the old definition stays and a fresh process fails | how often agents meet it |
| `test/perf/loop_overhead.clj` | measurement | the hooks' cost (loop-design §12) | — |

No controlled comparison has been run. Nothing above supports a claim that the loop helps.

## 8. Further questions (added after the second review)

These extend the two experiments. Each says where it is measured, so that none needs a separate
programme. They are not hypotheses yet: hypotheses are fixed in §5 before the first held-out
run that measures them.

1. **Loading is not behavioural correctness.** How often does a run end with every change
   *loaded* (level 2 of loop-design §4) while the hidden checks fail (level 5)? Does "loaded"
   lead agents to claim the change works without checking? Measured in Experiment 1 (A–B). Each
   final message is classified by the strongest evidence level the run actually had, against
   what the message claims. The *incorrect claims about runtime state* and *loaded but not
   effective* metrics (§4) are its components.
2. **Stale definitions.** A task kind with renames, removals and moved definitions, built on the
   deterministic fixture's pattern. Measure how often a run passes the live check but fails the
   fresh-process check, and whether the agent notices. If formwork ever reports leftover
   definitions (loop-design §16, open 1), an arm with that note against one without it, with
   false positives counted.
3. **Fresh-process reproducibility.** Every run ends with a fresh-process load and check (level 4)
   next to the live one. This gives the rate of runs where the two disagree, by arm, and whether
   agents run fresh checks unprompted (run 2 tried to and was refused by its permission mode).
4. **Several agents on one project.** Two sessions on one running application, as in runs 8–9:
   - tasks on separate files and on overlapping ones;
   - misdelivery (zero by construction; measured anyway);
   - the developer's effort to choose a session;
   - one agent's edits superseding the other's ("changed after your last edit");
   - conflicting edits, and the time to a correct state of both changes.
   Measured with the simulated developer, as Experiment 2's P arms, plus a small human pilot for
   the effort of choosing.
5. **Evidence-backed completion claims.** How reliable is the agent's "done"? It is measured as
   precision: of the runs whose final message claims success, how many pass the hidden checks
   in a fresh process. The question is whether loader feedback raises that precision or only
   the agent's confidence (A–B, exploratory). It is also measured whether the agent's claims
   cite evidence at the right level ("loaded" vs "tests pass" vs "works").

## 9. Not now

Step 0 is implemented and validated without this programme. Running it needs a decision, as the
research's experiments did: it takes the model server for days, and its results decide defaults.
