// formwork extension for the Pi coding agent.
//
// What it does (nothing here needs the model to ask for it):
//   * after `edit` / `write` on a Clojure file: `formwork after-edit` — fixes unbalanced
//     delimiters when that is safe, and appends the problems the change introduced to the
//     tool result (one check per file per assistant turn, after its last edit);
//   * after any other tool that can change files (`bash`, tools of other extensions; not
//     `read`, `grep`, `find`, `ls`): `formwork after-command` — the same check for the files
//     it changed;
//   * before the agent stops: what Claude Code's Stop hook does — when a changed file does not
//     read, or automatic verification finds tests failing, the agent is told and continues
//     (once; not again in a row);
//   * when switched on (off by default, as in the research): after the last tool call of an
//     assistant turn `formwork verify` — the project's tests, and what is new (newly failing,
//     now passing, does not load, hangs) appended to that tool result; formatting of the
//     changed forms after an edit, after a turn, or when the agent finishes;
//   * when switched on: tools `clj_eval` (persistent project REPL with safe reload) and
//     `clj_test` (fresh-process test run, condensed report), and the form-level tools;
//   * where a process of the project reports to formwork (the formwork-report library; see
//     docs/loop-design.md): after an edit, whether the project's own loader loaded the agent's
//     text (appended to the tool result); with the user's next prompt, what the developer pointed
//     at or shared through the project's tools; and before stopping, a failed load of the agent's
//     own text, as the Stop hook does.
//
// Settings come from formwork itself (`formwork config --json`), with the same precedence
// as every other adapter: environment (FORMWORK_VERIFY, FORMWORK_TOOLS, FORMWORK_FORMAT_AUTO,
// …) > .formwork.edn > the project's tooling > ~/.config/formwork/config.edn > defaults.
// They are read again at every prompt; a change to the tools (FORMWORK_TOOLS, :tools) takes
// effect when Pi starts again. All of this in a Clojure project (deps.edn, bb.edn, project.clj
// or shadow-cljs.edn here or above), and at the root of a monorepo with Clojure projects below
// it. Anywhere else only a Clojure file the agent edits is checked, as the hooks of other
// harnesses do; nothing else runs.
//
// formwork runs on Babashka: `bb` on PATH, or FORMWORK_BB. Without it the extension says so
// once (in a Clojure project) and then stays out of the way.
//
//   FORMWORK_BB     the Babashka executable (default: bb on PATH)
//   FORMWORK_BIN    a formwork launcher to run instead of Babashka directly
//
// Install: `pi install git:github.com/mapidentity/formwork` (add -l for this project only),
// or `pi -e /path/to/adapters/pi/formwork.ts`.
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";
import { Type } from "typebox";
import { execFileSync, spawn } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

// formwork's own directory (this file is adapters/pi/formwork.ts in it)
const HOME = fileURLToPath(new URL("../..", import.meta.url));

// The command that runs formwork: Babashka with formwork's bb.edn, without a shell, so paths
// with spaces and Windows need nothing special.
const COMMAND: [string, string[]] = process.env.FORMWORK_BIN
	? [process.env.FORMWORK_BIN, []]
	: [process.env.FORMWORK_BB || "bb", ["--config", join(HOME, "bb.edn"), "--deps-root", HOME, "-m", "formwork.main"]];

const BABASHKA_MISSING =
	"formwork is installed but Babashka (bb) was not found, so it does nothing. " +
	"Install Babashka (https://github.com/babashka/babashka#installation) or set FORMWORK_BB, then start Pi again.";

// Does `dir` or a directory above it hold a Clojure project? (Mirrors formwork's own test, for
// when formwork itself cannot run.)
function inClojureProject(dir: string): boolean {
	for (let d = resolve(dir); ; d = dirname(d)) {
		if (["deps.edn", "bb.edn", "project.clj", "shadow-cljs.edn"].some((m) => existsSync(join(d, m)))) return true;
		if (dirname(d) === d) return false;
	}
}

type Settings = { clojureProject: boolean; modules: string[]; tools: Set<string>; verify: string; formatAuto: string };

// The effective settings for the project in `cwd`; or why formwork cannot run.
function loadSettings(cwd: string): Settings | { problem: string } {
	try {
		const [cmd, base] = COMMAND;
		const out = execFileSync(cmd, [...base, "config", "--json"], { cwd, encoding: "utf8", timeout: 60_000, stdio: ["ignore", "pipe", "pipe"] });
		const c = JSON.parse(out);
		const v = (k: string) => c.settings?.[k]?.value;
		return {
			clojureProject: Boolean(c["clojure-project"]),
			modules: Array.isArray(c.modules) ? c.modules : [],
			tools: new Set<string>(v("tools") ?? []),
			verify: String(v("verify/auto") ?? "off"),
			formatAuto: String(v("format/auto") ?? "off"),
		};
	} catch (e) {
		const err = e as NodeJS.ErrnoException & { stderr?: string };
		if (err.code === "ENOENT") return { problem: BABASHKA_MISSING };
		const detail = (err.stderr || err.message || "").trim().split("\n")[0];
		return { problem: `formwork is not active: ${detail}` };
	}
}

const CLOJURE_FILE = /\.(clj|cljs|cljc|cljd|bb|edn)$/;
// Tools that do not change files: no check after them. Every other tool might (`bash`, and the
// tools of other extensions or MCP bridges, which formwork cannot see into).
const READ_ONLY = new Set(["read", "grep", "find", "ls", "clj_outline", "clj_test"]);
const TEST_SUMMARY = /Ran \d+ tests containing \d+ assertions/;

type Run = { code: number; out: string };

// Set when formwork cannot be started any more (Babashka removed mid-session): it is then
// reported once, not after every tool call.
let unavailable: string | undefined;

// How long the check after a tool may take: a change to a large file costs up to about 8 s per
// MB to check, and `:files {:max-mb N}` lets a project follow files up to N MB (formwork.cli/hook-mb).
const CHECK_TIMEOUT_MS = 300_000;

// `json`: the command answers in JSON on stdout (the hook); its stderr is not mixed in, so that a
// warning there cannot make the answer unreadable after pointers were already taken
function formwork(args: string[], cwd: string, opts: { input?: string; timeoutMs?: number; signal?: AbortSignal; json?: boolean } = {}): Promise<Run> {
	if (unavailable) return Promise.resolve({ code: 127, out: "" });
	return new Promise((done) => {
		const [cmd, base] = COMMAND;
		const child = spawn(cmd, [...base, ...args], { cwd, stdio: ["pipe", "pipe", "pipe"], signal: opts.signal });
		let out = "";
		const timer = setTimeout(() => child.kill("SIGKILL"), opts.timeoutMs ?? 120_000);
		child.stdout.on("data", (d) => (out += d));
		child.stderr.on("data", (d) => {
			if (opts.json) process.stderr.write(d);
			else out += d;
		});
		child.on("error", (e: NodeJS.ErrnoException) => {
			clearTimeout(timer);
			if (e.code === "ENOENT") unavailable = BABASHKA_MISSING;
			done({ code: 127, out: e.code === "ENOENT" ? "" : `formwork could not be run: ${e.message}` });
		});
		child.on("close", (code) => {
			clearTimeout(timer);
			done({ code: code ?? 137, out: out.trimEnd() });
		});
		child.stdin.on("error", () => {});
		child.stdin.end(opts.input ?? "");
	});
}

const text = (s: string) => [{ type: "text" as const, text: s }];

// The session's id, which formwork uses to tell this agent's edits from other sessions' (and to
// deliver a pointer to one session only).
type SessionCtx = { sessionManager?: { getSessionId?: () => string | undefined; getSessionName?: () => string | undefined } };
const sessionOf = (ctx: SessionCtx): string[] => {
	try {
		const id = ctx.sessionManager?.getSessionId?.();
		return id ? ["--session", id] : [];
	} catch {
		return [];
	}
};
// How the live loop's session registry names this session to the project's tools: the harness,
// and the session's name when it has one (`pi --name`).
// This Pi process's secret for attached evaluation (clj_attached_eval). formwork registers its
// hash with the session when the session starts, and `formwork attached-eval` serves only calls
// that carry the secret and come from this process. Session ids are no secret, so without it a
// command the agent runs could simply name an admitted session. It is a safeguard of formwork's
// own interface, not a barrier: a process of the same user can still get around formwork
// (docs/attach.md, "Security limits"). Kept on globalThis, so that /reload, which loads this
// file again in the same process, keeps it.
const KEY_SLOT = Symbol.for("formwork.attached-eval.key");
const processKey = (): string => {
	const g = globalThis as unknown as Record<symbol, string | undefined>;
	return (g[KEY_SLOT] ??= randomBytes(32).toString("hex"));
};
const KEY_HASH = createHash("sha256").update(processKey()).digest("hex");

const registryArgs = (ctx: SessionCtx): string[] => {
	let name: string | undefined;
	try {
		name = ctx.sessionManager?.getSessionName?.();
	} catch {
		name = undefined;
	}
	return ["--harness", "pi", "--key-hash", KEY_HASH, ...(name ? ["--label", name] : [])];
};
// The hook event's session_id field, when Pi gives the session an id.
const sessionField = (ctx: SessionCtx): { session_id?: string } => {
	const id = sessionOf(ctx)[1];
	return id ? { session_id: id } : {};
};

export default function (pi: ExtensionAPI) {
	const loaded = loadSettings(process.cwd());
	if ("problem" in loaded) {
		// only where formwork would have had work to do, and only once
		if (inClojureProject(process.cwd())) {
			pi.on("session_start", async (_event, ctx) => {
				if (ctx.hasUI) ctx.ui.notify(loaded.problem, "warning");
				else console.error(loaded.problem);
			});
		}
		return;
	}
	// a Clojure project, or a monorepo root with Clojure projects below it; elsewhere only edited
	// Clojure files are checked
	const PROJECT = loaded.clojureProject || loaded.modules.length > 0;
	const TOOLS = PROJECT ? loaded.tools : new Set<string>();
	let VERIFY = PROJECT && loaded.verify !== "off";
	let FORMAT = PROJECT ? loaded.formatAuto : "off"; // off | edit | batch | finish
	// settings changed during the session (.formwork.edn, `formwork trust`) apply from the next prompt
	pi.on("agent_start", async (_event, ctx) => {
		if (!PROJECT) return;
		const now = loadSettings(ctx.cwd);
		if ("problem" in now) return;
		VERIFY = now.verify !== "off";
		FORMAT = now.formatAuto;
	});
	let told = false;
	const tell = (ctx: { hasUI: boolean; ui: { notify(m: string, t?: "info" | "warning" | "error"): void } }) => {
		if (!unavailable || told) return;
		told = true;
		if (ctx.hasUI) ctx.ui.notify(unavailable, "warning");
		else console.error(unavailable);
	};
	const formatted = (r: Run) => (r.code === 0 && /formatted \d+ form/.test(r.out) ? r.out : "");

	// Edits to one file inside one assistant turn are checked once, after the last of them:
	// the intermediate states of a multi-step change are often unbalanced on purpose.
	const pending = new Map<string, number>();
	const dirty = new Set<string>();
	// The text of a file before the first of those edits: the change is judged against it (what
	// is new, and whether a repair would take in lines the change did not touch), also where
	// formwork has no snapshot of the file (outside the session's project).
	const before = new Map<string, string | undefined>();
	const readText = (path: string): string | undefined => {
		try {
			return readFileSync(path, "utf8");
		} catch {
			return undefined;
		}
	};
	// The tool calls of the current assistant turn: verification runs once, after the last of them.
	let batchTotal = 0;
	const settled = new Set<string>();
	const checks = new Set<Promise<unknown>>();

	const clojurePath = (event: { toolName: string; input: unknown }, cwd: string): string | undefined => {
		if (event.toolName !== "edit" && event.toolName !== "write") return undefined;
		const p = (event.input as { path?: unknown } | undefined)?.path;
		return typeof p === "string" && CLOJURE_FILE.test(p) ? resolve(cwd, p) : undefined;
	};

	pi.on("session_start", async (_event, ctx) => {
		pending.clear();
		dirty.clear();
		before.clear();
		if (!PROJECT) return;
		// the same as Claude Code's SessionStart hook: remember the files; and what the user
		// should know (once): a missing clj-kondo, a .formwork.edn waiting for `formwork trust`
		const r = await formwork(["hook", ...registryArgs(ctx as SessionCtx)], ctx.cwd, {
			input: JSON.stringify({ hook_event_name: "SessionStart", cwd: ctx.cwd, ...sessionField(ctx as SessionCtx) }),
			timeoutMs: 180_000,
			json: true,
		});
		let message: string | undefined;
		try {
			message = r.out ? JSON.parse(r.out).systemMessage : undefined;
		} catch {
			message = undefined;
		}
		if (message) {
			if (ctx.hasUI) ctx.ui.notify(message, "info");
			else console.error(message);
		}
		tell(ctx);
	});

	pi.on("turn_start", async () => {
		pending.clear();
		dirty.clear();
		before.clear();
		settled.clear();
		checks.clear();
		batchTotal = 0;
	});

	pi.on("message_end", async (event) => {
		const m = (event as { message?: { role?: string; content?: unknown } }).message;
		if (m?.role !== "assistant" || !Array.isArray(m.content)) return;
		batchTotal = m.content.filter((c: { type?: string }) => c?.type === "toolCall").length;
		settled.clear();
	});

	// Calls that never execute (unknown tool, invalid arguments, blocked) end without a tool_result.
	pi.on("tool_execution_end", async (event) => {
		settled.add((event as { toolCallId: string }).toolCallId);
	});

	pi.on("tool_call", async (event, ctx) => {
		const path = clojurePath(event, ctx.cwd);
		if (!path) return;
		pending.set(path, (pending.get(path) ?? 0) + 1);
		if (!before.has(path)) before.set(path, readText(path));
	});

	// The check that belongs to one tool result: its note, or "" when there is nothing to say.
	const check = async (
		event: { toolName: string; input: unknown; isError: boolean; content: unknown[] },
		cwd: string,
		session: string[],
		signal?: AbortSignal,
	): Promise<string> => {
		const path = clojurePath(event, cwd);
		if (path) {
			const left = Math.max(0, (pending.get(path) ?? 1) - 1);
			pending.set(path, left);
			if (!event.isError) dirty.add(path);
			if (left > 0) return "";
			const old = before.get(path);
			before.delete(path);
			if (!dirty.has(path)) return "";
			dirty.delete(path);
			const args = old === undefined ? ["after-edit", path, ...session] : ["after-edit", path, "--before", "-", ...session];
			const note = (await formwork(args, cwd, { input: old, signal, timeoutMs: CHECK_TIMEOUT_MS })).out;
			if (FORMAT !== "edit") return note;
			return [note, formatted(await formwork(["format", path, ...session], cwd, { signal }))].filter((n) => n).join("\n\n");
		}
		if (!PROJECT || READ_ONLY.has(event.toolName) || event.toolName === "edit" || event.toolName === "write") return "";
		if ([...pending.values()].some((n) => n > 0)) return ""; // an edit in this turn is still running
		const note = (await formwork(["after-command", ...session], cwd, { signal, timeoutMs: CHECK_TIMEOUT_MS })).out;
		if (event.toolName === "bash") {
			// the agent ran the tests itself: remember what it saw instead of running them again
			const output = event.content.map((c) => (c as { text?: string }).text ?? "").join("\n");
			const command = String((event.input as { command?: unknown } | undefined)?.command ?? "");
			if (VERIFY && TEST_SUMMARY.test(output)) {
				await formwork(["verify", "--seen", "--command", command], cwd, { input: output, signal });
			}
		}
		return note;
	};

	pi.on("tool_result", async (event, ctx) => {
		settled.add(event.toolCallId);
		const last = batchTotal > 0 && settled.size >= batchTotal;
		const running = check(event, ctx.cwd, sessionOf(ctx as SessionCtx), ctx.signal);
		checks.add(running);
		const notes = [await running];
		if (last && (VERIFY || FORMAT === "batch")) {
			await Promise.allSettled([...checks]); // repairs of sibling results come first
			if (FORMAT === "batch") notes.push(formatted(await formwork(["format", ...sessionOf(ctx as SessionCtx)], ctx.cwd, { signal: ctx.signal })));
			if (VERIFY) notes.push((await formwork(["verify"], ctx.cwd, { timeoutMs: 150_000, signal: ctx.signal })).out);
		}
		tell(ctx);
		const extra = notes.filter((n) => n);
		if (extra.length > 0) return { content: [...event.content, ...text(extra.join("\n\n"))] };
	});

	if (!PROJECT) return;

	// Before the agent stops for good (retries and queued messages are done): Claude Code's
	// Stop hook. It formats what changed when formatting is asked for at the finish; and when
	// a changed file does not read, or automatic verification finds tests failing, the agent is
	// told and continues. Once: the next stop in a row is let through, as `stop_hook_active`
	// does in Claude Code.
	// With the user's prompt (never one an extension or the harness sends): what the developer
	// pointed at or shared through the project's own tools since, and what the project's loader
	// reported about the agent's edits — Claude Code's UserPromptSubmit hook. One message.
	// The session ends (not when Pi only reloads its extensions): the session registry stops
	// counting it as a destination for the developer's pointers.
	pi.on("session_shutdown", async (event, ctx) => {
		if ((event as { reason?: string }).reason === "reload") return;
		const field = sessionField(ctx as SessionCtx);
		if (!field.session_id) return;
		await formwork(["hook"], ctx.cwd, {
			input: JSON.stringify({ hook_event_name: "SessionEnd", cwd: ctx.cwd, ...field }),
			timeoutMs: 10_000,
		});
	});

	pi.on("before_agent_start", async (event, ctx) => {
		if ((event as { messageType?: string }).messageType !== "user") return;
		const id = sessionOf(ctx as SessionCtx)[1];
		if (!id) return;
		const r = await formwork(["hook", ...registryArgs(ctx as SessionCtx)], ctx.cwd, {
			input: JSON.stringify({ hook_event_name: "UserPromptSubmit", cwd: ctx.cwd, session_id: id }),
			timeoutMs: 30_000,
			json: true,
		});
		let context: string | undefined;
		let notice: string | undefined;
		try {
			const out = r.out ? JSON.parse(r.out) : undefined;
			context = out?.hookSpecificOutput?.additionalContext;
			notice = typeof out?.systemMessage === "string" ? out.systemMessage : undefined;
		} catch {
			context = undefined;
		}
		// for the developer, not the model: a pointer held back because another session may
		// have been meant
		if (notice) {
			if (ctx.hasUI) ctx.ui.notify(notice, "warning");
			else console.error(notice);
		}
		if (typeof context !== "string" || !context) return;
		return { message: { customType: "formwork", content: context, display: true } };
	});

	let continued = false;
	pi.on("agent_before_settle", async (event, ctx) => {
		const r = await formwork(["hook", ...registryArgs(ctx as SessionCtx)], ctx.cwd, {
			input: JSON.stringify({ hook_event_name: "Stop", cwd: ctx.cwd, stop_hook_active: continued, ...sessionField(ctx as SessionCtx) }),
			timeoutMs: 180_000,
			signal: ctx.signal,
			json: true,
		});
		tell(ctx);
		let reason: string | undefined;
		try {
			const out = r.out ? JSON.parse(r.out) : undefined;
			reason = out?.decision === "block" && typeof out.reason === "string" ? out.reason : undefined;
		} catch {
			reason = undefined;
		}
		if (!reason || continued) return;
		continued = true;
		const entries = (event as { entries?: unknown[] }).entries ?? [];
		return {
			entries: [...entries, { type: "custom_message", customType: "formwork", content: `formwork: ${reason}`, display: true }],
			continue: true,
		};
	});
	pi.on("agent_settled", async () => {
		continued = false;
	});

	// /formwork [doctor|setup|trust|config|version]: for the user, without asking the model
	const SUBCOMMANDS = ["doctor", "setup", "trust", "config", "version"];
	pi.registerCommand("formwork", {
		description: "formwork: doctor (what it found and does here), setup (fetch clj-kondo / formatter), trust, config, version",
		getArgumentCompletions: (prefix) => SUBCOMMANDS.filter((c) => c.startsWith(prefix)).map((c) => ({ value: c, label: c })),
		handler: async (args, ctx) => {
			const [sub = "doctor", ...rest] = args.trim().split(/\s+/).filter((a) => a);
			if (!SUBCOMMANDS.includes(sub)) {
				ctx.ui.notify(`formwork: unknown command ${sub}; one of ${SUBCOMMANDS.join(", ")}`, "warning");
				return;
			}
			const r = await formwork([sub, ...rest], ctx.cwd, { timeoutMs: 600_000 });
			pi.sendMessage({ customType: "formwork", content: r.out || unavailable || "(no output)", display: true });
		},
	});

	if (TOOLS.has("eval")) {
		pi.registerTool({
			name: "clj_eval",
			label: "clj eval",
			description:
				"Evaluate Clojure code in the project's running REPL and return what it prints and the value of each form. All project and test namespaces are on the classpath; files you changed are reloaded automatically before each call, and definitions made here persist between calls. Use it to try expressions, call project functions with real data, reproduce a bug, or look things up with (doc f) and (source f). Much faster and safer than `clojure -e` in bash (no shell quoting).",
			promptSnippet: "Evaluate Clojure code in the project's running REPL",
			promptGuidelines: ["Use clj_eval to try out code and check behaviour in the running REPL instead of `clojure -e` in bash"],
			parameters: Type.Object({
				code: Type.String({
					description: "Clojure code: one or more forms, e.g. (require '[shop.cart :as cart]) (cart/add-item {} \"A1\" 2)",
				}),
				ns: Type.Optional(
					Type.String({
						description: "Namespace to evaluate in (optional, default user). Use a project namespace to call its private functions.",
					}),
				),
				timeout: Type.Optional(Type.Integer({ description: "Timeout in seconds (optional, default 30)" })),
			}),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const seconds = Math.min(params.timeout ?? 30, 600);
				const args = ["eval", "--timeout", String(seconds), ...(params.ns ? ["--ns", params.ns] : [])];
				const r = await formwork(args, ctx.cwd, { input: params.code, timeoutMs: (seconds + 120) * 1000, signal });
				return { content: text(r.out || "(no output)"), details: { exit: r.code }, isError: r.code !== 0 };
			},
		});
	}

	// Attached evaluation (experimental, docs/attach.md): only from the user's own settings
	// (FORMWORK_TOOLS or ~/.config/formwork/config.edn), never from a repository's .formwork.edn.
	// formwork decides; this asks Pi's user once per session when the developer has not admitted
	// the session in the terminal, and refuses without a dialog (print and RPC modes).
	if (TOOLS.has("attached-eval")) {
		const ADMIT = "Yes, allow this Pi session";
		// sessions whose user answered No: not asked again (until the developer admits the session
		// in a terminal, after which formwork no longer asks for a dialog)
		const declined = new Set<string>();
		pi.registerTool({
			name: "clj_attached_eval",
			label: "clj attached eval",
			description:
				"Optional. Evaluates Clojure code in the developer's own running process (their application, with its live state), through its nREPL, only as far as the developer authorized it: they attach the process in a terminal (`formwork attach`), and admit this session there or in Pi's dialog. Without that it says so; there is nothing to work around. Use it to look at the running application: what a function returns with the live data, what an atom or component holds, why a value differs from what the source suggests. It is not read-only: what your code does happens in the developer's process. Its data and state are the developer's: change them only as far as the task asks, here, through the application's HTTP interface or in the developer's terminal, and put back what you change. Definitions go into your own scratch namespace; var and namespace changes are accepted there only. The code must read as Clojure: malformed code is refused, not repaired. It never loads code: edit the files, and the project's own loader loads them and reports. Do not start, stop or reset the application. Results are observations of one process at one moment, not verification. Not clj_eval: clj_eval runs in a separate REPL that formwork starts.",
			promptSnippet: "Evaluate Clojure code in the developer's attached, running application",
			parameters: Type.Object({
				code: Type.String({ description: "Clojure code: one or more forms, evaluated one at a time" }),
				ns: Type.Optional(Type.String({ description: "A loaded namespace of the application to evaluate in (optional; default: your scratch namespace)" })),
				runtime: Type.Optional(Type.String({ description: "The runtime id, when several processes are attached (optional)" })),
				timeout: Type.Optional(Type.Integer({ description: "Timeout in seconds (optional, default 30, at most 600)" })),
			}),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const session = sessionOf(ctx as SessionCtx);
				if (session.length === 0) {
					return { content: text("Not evaluated: Pi did not give this session an id, so formwork cannot tell whether it is admitted."), details: {}, isError: true };
				}
				const seconds = Math.min(Math.max(params.timeout ?? 30, 1), 600);
				const args = ["attached-eval", ...session, "--timeout", String(seconds), "--json",
					...(params.ns ? ["--ns", params.ns] : []), ...(params.runtime ? ["--to", params.runtime] : [])];
				const run = async (extra: string[]) => {
					const r = await formwork([...args, ...extra], ctx.cwd, {
						input: JSON.stringify({ code: params.code, key: processKey() }),
						timeoutMs: (seconds + 40) * 1000,
						signal,
						json: true,
					});
					try {
						return JSON.parse(r.out) as { status?: string; text?: string; confirm?: { grant: string; title: string; message: string } };
					} catch {
						return { status: "error", text: r.out || "formwork gave no answer" };
					}
				};
				let r = await run(ctx.hasUI ? ["--confirm-check"] : []);
				if (r.status === "confirm" && r.confirm) {
					if (declined.has(session[1])) {
						return {
							content: text("Not evaluated: Pi's user declined attached evaluation for this session, and is not asked again. Work from the source; the developer can still admit this session in a terminal (`formwork attach --admit`)."),
							details: {},
							isError: true,
						};
					}
					// "No" first, so that a stray Enter does not admit the session
					const choice = await ctx.ui.select(`${r.confirm.title}\n${r.confirm.message}`, ["No", ADMIT], { blockedKind: "permission" });
					if (choice !== ADMIT) {
						declined.add(session[1]);
						return {
							content: text("Not evaluated: Pi's user declined attached evaluation for this session. Do not try again; work from the source, or ask the user."),
							details: {},
							isError: true,
						};
					}
					// the grant the dialog showed: formwork admits nothing if it changed meanwhile
					r = await run(["--admit-confirmed", r.confirm.grant]);
				}
				return { content: text(r.text || "(no output)"), details: { status: r.status }, isError: r.status !== "ok" };
			},
		});
	}

	if (TOOLS.has("test")) {
		pi.registerTool({
			name: "clj_test",
			label: "clj test",
			description:
				"Run the project's tests in a fresh process and return a condensed report: the totals plus, for each failing assertion, its location, expected/actual and the relevant stack frames.",
			promptSnippet: "Run the project's tests and get a condensed report",
			promptGuidelines: ["Use clj_test to run tests (not bash)"],
			parameters: Type.Object({
				target: Type.String({
					description:
						"What to run: `all` for every test, a test namespace (e.g. shop.cart-test), or one test var (e.g. shop.cart-test/add-item-test)",
				}),
				timeout: Type.Optional(Type.Integer({ description: "Timeout in seconds (optional, default 180)" })),
			}),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const seconds = Math.min(params.timeout ?? 180, 1800);
				const r = await formwork(["test", params.target, "--timeout", String(seconds)], ctx.cwd, {
					timeoutMs: (seconds + 30) * 1000,
					signal,
				});
				return { content: text(r.out || "(no output)"), details: { exit: r.code }, isError: r.code !== 0 };
			},
		});
	}

	if (TOOLS.has("outline")) {
		pi.registerTool({
			name: "clj_outline",
			label: "clj outline",
			description:
				"Show the structure of a Clojure file (every top-level form with its line range, name, arguments and first docstring line) or of a directory (every namespace with its public names) without reading the code.",
			promptSnippet: "Show the structure of a Clojure file or directory",
			promptGuidelines: ["Use clj_outline to see what a file or directory contains before reading it"],
			parameters: Type.Object({ path: Type.String({ description: "File or directory" }) }),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const r = await formwork(["outline", params.path], ctx.cwd, { signal });
				return { content: text(r.out || "(empty)"), details: { exit: r.code }, isError: r.code !== 0 };
			},
		});
	}

	if (TOOLS.has("replace-form")) {
		pi.registerTool({
			name: "clj_replace_form",
			label: "clj replace form",
			description:
				"Replace one top-level form (defn, def, defmethod, ns, ...) of a Clojure file with new code. The form is addressed by its name, so no old text has to be reproduced.",
			promptSnippet: "Replace a top-level Clojure form by name",
			promptGuidelines: ["Use clj_replace_form / clj_insert_form to rewrite or add whole definitions; use edit for small changes inside one"],
			executionMode: "sequential",
			parameters: Type.Object({
				path: Type.String({ description: "File to change" }),
				name: Type.String({ description: "Name of the form, e.g. total-price (for a defmethod: name and dispatch value, e.g. `area :circle`)" }),
				code: Type.String({ description: "The complete new form(s) that replace it" }),
			}),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const r = await formwork(["replace-form", params.path, params.name, ...sessionOf(ctx as SessionCtx)], ctx.cwd, { input: params.code, signal });
				return { content: text(r.out), details: { exit: r.code }, isError: r.code !== 0 };
			},
		});
	}

	if (TOOLS.has("insert-form")) {
		pi.registerTool({
			name: "clj_insert_form",
			label: "clj insert form",
			description:
				"Insert new top-level code into a Clojure file: before or after a named form, or at the end of the file when neither is given.",
			promptSnippet: "Insert new top-level Clojure code next to a named form",
			executionMode: "sequential",
			parameters: Type.Object({
				path: Type.String({ description: "File to change" }),
				code: Type.String({ description: "The complete new form(s)" }),
				before: Type.Optional(Type.String({ description: "Insert before the form with this name" })),
				after: Type.Optional(Type.String({ description: "Insert after the form with this name" })),
			}),
			async execute(_id, params, signal, _onUpdate, ctx) {
				const where = params.before ? ["--before", params.before] : params.after ? ["--after", params.after] : [];
				const r = await formwork(["insert-form", params.path, ...where, ...sessionOf(ctx as SessionCtx)], ctx.cwd, { input: params.code, signal });
				return { content: text(r.out), details: { exit: r.code }, isError: r.code !== 0 };
			},
		});
	}
}
