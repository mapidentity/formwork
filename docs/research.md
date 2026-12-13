# The research behind formwork

formwork came out of a research programme on AI-assisted Clojure development with a locally
served open-weight model. The question, benchmark, every run, the analysis and the full report
are in [mapidentity/formwork-research](https://github.com/mapidentity/formwork-research)
(report: `report/REPORT.md`). This page summarizes what that research does and does not support
about formwork.

The setup:
- one model, `Qwen4-35B-A3B` at 3-bit quantization, on one llama.cpp server with one slot;
- a benchmark of 25 Clojure development tasks with hidden tests (8 small standalone projects;
  17 tasks on one 15-namespace application, 8 of them held out until the end);
- 40 single-edit items and single-request probes;
- 3,411 agent runs and single-request trials, all on 2026-12-11.

## Established by measurement

- **Automatic checks substantially reduce the turns an agent spends repairing unreadable
  Clojure files.** The checks are delimiter repair that is reported, the clj-kondo findings a
  change introduced, and bounded test runs, delivered in the results of the tools the agent
  already uses. Turns spent on unreadable files:

  | tasks | change |
  |---|---|
  | standalone (development) | −81% (2.3 → 0.4 per run, p < 0.001) |
  | larger project, development | −87% |
  | larger project, held out | −66% (p = 0.12, not significant on its own) |
  | all 17 tasks of the larger project | −71% (p = 0.004) |

  Report §7.1, §7.7, §7.8.
- **Reported repair of closing delimiters is safe.** On 2,649 synthetic errors in closing
  delimiters, the repair restored the original 2,648 times and was never wrong. In agent runs,
  159 of 173 repairs gave the structure the model meant. None of the other fourteen reached
  final code: every repair is shown with the lines it changed (§7.2).
- **Help the model has to choose is chosen inconsistently.** On the larger project, the model
  used clojure-mcp's REPL in 16 of 18 runs, but its delimiter-repair tool in only 3 of the 7
  runs that met a reader error. Those runs took as many turns as the baseline, and 21% more
  than the arm in which the same kind of help arrived unasked (p = 0.022; development tasks)
  (§7.6, §7.7). formwork therefore delivers its help without adding tools.

## Not established

The research did **not** establish general improvements in:

- **task correctness**: the pass rate did not change measurably with any tool tried. The model
  passes about nine tasks in ten without them;
- **total inference turns**, **total token consumption** or **overall execution time**: on the
  development tasks, the configurations with checks needed 19% fewer turns and 24% fewer output
  tokens. On the eight held-out tasks, turns and output tokens did not fall (+6% and +5%). The
  held-out evaluation did not confirm the broader efficiency gains seen during development;
- **general coding-agent performance**: nothing measured here touched the failures that remain,
  which are semantic (concurrency, laziness, requirements the visible tests do not check).

The limits of the evidence:
- one model in one quantization;
- small, AI-written tasks;
- two or three runs per task and arm;
- pass-rate differences below about twenty points cannot be detected;
- only one comparison was repeated on held-out tasks.

Nothing was measured with other models. There is no evidence for or against a benefit with
frontier models.

## What the defaults follow from

| default | basis |
|---|---|
| delimiter repair: on | measured: the robust effect, and safe when reported |
| incremental diagnostics: on, broken and suspicious findings only | measured as part of the checks. The filter is the one the experiments used; style findings were not part of it |
| automatic verification: off | measured: no benefit on top of the checks; the selection rule chose the arm without it |
| agent tools (REPL, form tools): off | measured: no pass-rate effect; form-level tools brought no measurable benefit, and expression-level editing made things worse (§7.4) |
| automatic formatting: off | **not measured**. Formatting changes text the model holds in its context, which may cost turns ([hypothesis]) |

## Engineering after the research

The product has been rebuilt and hardened since the experiments. These are engineering
decisions and tests, **not** results of the research:
- project-first discovery of lint, formatter, test and runtime configuration;
- Babashka as the only requirement;
- trust for project-requested automatic runs;
- atomic, locked state;
- process-tree cleanup and output limits;
- the location of missing string quotes;
- lower overhead on large projects;
- the Pi and Claude Code packages.

Where they were measured, it was without a model: for example the quote location on three code
bases (`test/quality/runaway_strings.clj`) and the overhead (`test/perf/overhead.clj`). See
[DESIGN.md](DESIGN.md), where every decision carries a label: measured, tested, judgment or
hypothesis.

## Open hypotheses

- **Automatic formatting.** Formatting after the agent finishes costs the agent nothing, while
  formatting after each edit costs turns. An experiment design is in DESIGN.md (Formatting).
- **Other conditions.** The checks' effect on unreadable files carries over to other models,
  larger code bases and other harnesses. The research's own advice is to repeat the
  measurements there.
- **The live development loop.** Telling the agent whether the project's own loader loaded its
  edit, and letting the developer point at what they mean, reduce the combined work of developer
  and agent; evaluating in the developer's running process adds to that. None of it is measured.
  The experiments, with hypotheses and stopping rules fixed in advance, are in
  [loop-research-plan.md](loop-research-plan.md).
