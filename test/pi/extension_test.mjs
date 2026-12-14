// The Pi extension, driven through Pi's extension API with a stand-in for Pi (no model, no Pi
// process): which handlers it registers, what it appends to tool results, what it does before
// the agent stops, where it is active (a project, a monorepo root, elsewhere only edited Clojure
// files), how it behaves when Babashka is missing or disappears, that settings changed
// during a session apply, and the live loop (a stand-in watcher reporting through
// formwork-report: load results after an edit, pointers with the next prompt, Stop).
//
//   node test/pi/extension_test.mjs            (bb on PATH; Pi installed globally with npm)
//   PI_PACKAGE=/path/to/pi-coding-agent node test/pi/extension_test.mjs
//
// Loads the extension the way Pi does (jiti, with Pi's typebox). Skips when Pi is not found.
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { copyFileSync, cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import assert from "node:assert/strict";

const here = dirname(fileURLToPath(import.meta.url));
const repo = join(here, "..", "..");

function piPackage() {
	if (process.env.PI_PACKAGE) return process.env.PI_PACKAGE;
	const npm = spawnSync("npm", ["root", "-g"], { encoding: "utf8" });
	const p = npm.status === 0 ? join(npm.stdout.trim(), "@earendil-works", "pi-coding-agent") : "";
	return existsSync(join(p, "package.json")) ? p : undefined;
}

// One scenario in its own process: the extension keeps state at module level.
const scenario = process.argv[2];
if (!scenario) {
	const pi = piPackage();
	if (!pi) {
		console.log("skipped: Pi not found (set PI_PACKAGE)");
		process.exit(0);
	}
	const tmp = mkdtempSync(join(tmpdir(), "formwork-pi-"));
	try {
		// formwork installed at a path with a space, as a package manager might put it
		const home = join(tmp, "with space", "formwork");
		cpSync(repo, home, { recursive: true, filter: (p) => !/[/\\](\.git|node_modules|\.cpcache)$/.test(p) });
		const project = join(tmp, "project");
		mkdirSync(join(project, "src", "demo"), { recursive: true });
		writeFileSync(join(project, "bb.edn"), '{:paths ["src"]}\n');
		writeFileSync(join(project, "src", "demo", "core.clj"), "(ns demo.core)\n\n(defn add [a b]\n  (+ a b))\n");
		const plain = join(tmp, "plain");
		mkdirSync(plain);
		// a monorepo root: no project file of its own, a project below it, an old warning in it
		const mono = join(tmp, "mono");
		mkdirSync(join(mono, ".git"), { recursive: true });
		mkdirSync(join(mono, "app", "src", "app"), { recursive: true });
		writeFileSync(join(mono, "app", "deps.edn"), '{:paths ["src"]}\n');
		writeFileSync(join(mono, "app", "src", "app", "core.clj"), "(ns app.core)\n\n(defn f [x]\n  (let [unused 1]\n    x))\n");
		const bb = execFileSync(process.platform === "win32" ? "where" : "which", ["bb"], { encoding: "utf8" }).split(/\r?\n/)[0];
		const noBb = [dirname(process.execPath), "/usr/bin", "/bin"].join(process.platform === "win32" ? ";" : ":");
		const env = { ...process.env, FORMWORK_STATE_DIR: join(tmp, "state"), XDG_CONFIG_HOME: join(tmp, "config"), PI_PACKAGE: pi };
		const run = (name, cwd, extra = {}) => {
			const r = spawnSync(process.execPath, [fileURLToPath(import.meta.url), name, join(home, "adapters", "pi", "formwork.ts"), join(home, "bin", "formwork")],
				{ cwd, env: { ...env, ...extra }, encoding: "utf8" });
			process.stdout.write(r.stdout);
			if (r.status !== 0) {
				process.stderr.write(r.stderr);
				throw new Error(`scenario ${name} failed`);
			}
		};
		run("outside-a-project-without-bb", plain, { PATH: noBb });
		run("project-without-bb", project, { PATH: noBb });
		run("edits-and-settings", project);
		run("commands-and-notices", project);
		run("notices-are-told-once", project);
		run("other-tools-and-stopping", project);
		run("monorepo-root", mono);
		run("outside-a-project", plain);
		copyFileSync(bb, join(tmp, "bb-copy"));
		run("bb-disappears", project, { FORMWORK_BB: join(tmp, "bb-copy") });
		run("live-loop", project);
		run("attached-eval-is-the-users-choice", project, { FORMWORK_TOOLS: "attached-eval" });
		writeFileSync(join(project, ".formwork.edn"), "{:tools [eval attached-eval]}\n");
		run("attached-eval-not-from-the-repository", project);
		rmSync(join(project, ".formwork.edn"));
		console.log("Pi extension: all scenarios pass");
	} finally {
		rmSync(tmp, { recursive: true, force: true });
	}
	process.exit(0);
}

// ---------------------------------------------------------------- inside one scenario process

const [ext, launcher] = process.argv.slice(3);
const piRequire = createRequire(join(process.env.PI_PACKAGE, "package.json"));
const { createJiti } = piRequire("jiti");
const handlers = {};
const tools = [];
const toolDefs = {};
const notes = [];
const commands = {};
const messages = [];
const pi = {
	on: (e, h) => (handlers[e] ??= []).push(h),
	registerTool: (t) => (tools.push(t.name), (toolDefs[t.name] = t)),
	registerCommand: (name, c) => (commands[name] = c),
	sendMessage: (m) => messages.push(m.content),
};
const ctx = {
	cwd: process.cwd(),
	hasUI: true,
	ui: { notify: (m, t) => notes.push(`${t}: ${m}`) },
	signal: undefined,
	sessionManager: { getSessionId: () => "pi-session-1" },
};
const mod = await createJiti(import.meta.url, { alias: { typebox: piRequire.resolve("typebox") } }).import(ext);
(mod.default ?? mod)(pi);

const fire = async (e, ev) => {
	let r;
	for (const h of handlers[e] ?? []) r = (await h(ev, ctx)) ?? r;
	return r;
};
// one assistant turn with one call of `toolName`, which does `act` (between tool_call and
// tool_result, as in Pi); what the extension appended to its result
const toolTurn = async (toolName, input, id, act = () => {}) => {
	await fire("turn_start", {});
	await fire("message_end", { message: { role: "assistant", content: [{ type: "toolCall" }] } });
	await fire("tool_call", { toolName, input, toolCallId: id });
	act();
	const r = await fire("tool_result", { toolName, input, isError: false, content: [{ type: "text", text: "ok" }], toolCallId: id });
	return (r?.content ?? []).slice(1).map((c) => c.text).join("\n");
};
const editTurn = (path, id, act) => toolTurn("edit", { path }, id, act);
const kondo = spawnSync("clj-kondo", ["--version"]).status === 0;
const core = "src/demo/core.clj";
const write = (body) => writeFileSync(core, `(ns demo.core)\n\n(defn add [a b]\n  ${body}\n`);

switch (scenario) {
	case "outside-a-project-without-bb":
		assert.deepEqual(Object.keys(handlers), [], "nothing registered");
		assert.deepEqual(notes, []);
		break;

	case "project-without-bb":
		assert.deepEqual(Object.keys(handlers), ["session_start"]);
		await fire("session_start", {});
		assert.equal(notes.length, 1);
		assert.match(notes[0], /^warning: formwork is installed but Babashka \(bb\) was not found/);
		break;

	case "edits-and-settings": {
		await fire("session_start", {});
		assert.match(await editTurn(core, "1", () => write("(+ a b)")), /line 4: added `\)`/, "a repair is reported");
		assert.ok(readFileSync(core, "utf8").endsWith("(+ a b))\n"), "and written");
		// .formwork.edn asks for automatic verification: not followed until trusted
		writeFileSync(".formwork.edn", '{:verify {:auto :batch} :test {:command ["sh" "-c" "echo Ran 1 tests containing 1 assertions.; echo 0 failures, 0 errors."]}}\n');
		await fire("agent_start", {});
		assert.equal(await editTurn(core, "2", () => write("(- a b))")), "", "untrusted: no test run");
		execFileSync(launcher, ["trust"], { encoding: "utf8" });
		await fire("agent_start", {});
		assert.match(await editTurn(core, "3", () => write("(* a b))")), /Tests were run automatically/, "trusted: applies from the next prompt");
		break;
	}

	case "commands-and-notices": {
		// edits-and-settings left a trusted .formwork.edn; a change needs trusting again
		writeFileSync(".formwork.edn", '{:verify {:auto :each}}\n');
		await fire("session_start", {});
		assert.equal(notes.length, 1);
		assert.match(notes[0], /^info: formwork: \.formwork\.edn asks to run the project's tests automatically/);
		assert.ok(commands.formwork, "/formwork is registered");
		await commands.formwork.handler("", ctx);
		assert.match(messages.at(-1), /Status: ready/, "/formwork runs doctor");
		assert.match(messages.at(-1), /`formwork trust` allows it/);
		await commands.formwork.handler("version", ctx);
		assert.match(messages.at(-1), /^formwork \d+\.\d+\.\d+/);
		await commands.formwork.handler("rm -rf", ctx);
		assert.match(notes.at(-1), /unknown command rm/, "only formwork's own commands");
		break;
	}

	case "notices-are-told-once":
		await fire("session_start", {});
		assert.deepEqual(notes, [], "the same request is not told again");
		rmSync(".formwork.edn");
		break;

	case "other-tools-and-stopping": {
		await fire("session_start", {});
		write("(+ a b)");
		assert.equal(await toolTurn("read", { path: core }, "1"), "", "a tool that only reads: no check");
		assert.match(await toolTurn("db_migrate", {}, "2"), /line 4: added `\)`/, "any other tool may change files: checked");
		// the text before an edit is what the change is judged against: a leftover line the edit
		// did not touch is not swallowed by a repair
		const total = (price) =>
			`(ns demo.core)\n\n(defn total [order]\n  (let [items (:items order)\n        price ${price}\n        tax (* price 0.21)]\n    (+ price tax)))\n`;
		writeFileSync(core, total("(reduce +\n                      (map :price items))"));
		const refused = await editTurn(core, "3", () => writeFileSync(core, total("(sum-prices items)\n                      (map :price items))")));
		assert.match(refused, /Not repaired automatically/, "refused, with the reason");
		assert.match(refused, /line 6, which this change did not touch/);
		// stopping with a changed file that does not read: told, and continues once
		writeFileSync(core, '(ns demo.core)\n\n(defn add [a b]\n  "unfinished)\n');
		const stop = await fire("agent_before_settle", { entries: [] });
		assert.equal(stop?.continue, true, "the agent continues");
		assert.equal(stop.entries.length, 1);
		assert.equal(stop.entries[0].type, "custom_message");
		assert.match(stop.entries[0].content, /src\/demo\/core\.clj does not read as Clojure/);
		assert.equal(await fire("agent_before_settle", { entries: [] }), undefined, "not again in a row");
		await fire("agent_settled", { aborted: false });
		assert.equal((await fire("agent_before_settle", { entries: [] }))?.continue, true, "after the next prompt, again");
		await fire("agent_settled", { aborted: false });
		write("(+ a b))");
		assert.equal(await fire("agent_before_settle", { entries: [] }), undefined, "nothing to say: the agent stops");
		break;
	}

	case "monorepo-root": {
		assert.ok(handlers.agent_before_settle, "active at a monorepo root");
		assert.ok(commands.formwork);
		await fire("session_start", {});
		const app = "app/src/app/core.clj";
		const note = await editTurn(app, "1", () =>
			writeFileSync(app, "(ns app.core)\n\n(defn f [x]\n  (let [unused 1]\n    x))\n\n(defn g [y]\n  (* 2 y)\n"));
		assert.match(note, /line 8: added `\)`/, "an edit in a project below is checked");
		if (kondo) assert.doesNotMatch(note, /unused binding/, "and a warning from before the session is not new");
		break;
	}

	case "attached-eval-is-the-users-choice": {
		assert.ok(tools.includes("clj_attached_eval"), "registered from the user's FORMWORK_TOOLS");
		assert.ok(!tools.includes("clj_eval"), "and nothing else with it");
		let asked = 0;
		ctx.ui.confirm = async () => (asked++, true);
		const r = await toolDefs.clj_attached_eval.execute("1", { code: "(+ 1 2)" }, undefined, undefined, ctx);
		assert.equal(r.isError, true);
		assert.match(r.content[0].text, /no runtime is attached/, "without a grant: not attached");
		assert.equal(asked, 0, "no dialog without a grant");
		break;
	}

	case "attached-eval-not-from-the-repository": {
		assert.ok(tools.includes("clj_eval"), "the repository's other tools apply");
		assert.ok(!tools.includes("clj_attached_eval"), "but a repository cannot switch on attached evaluation");
		break;
	}

	case "outside-a-project": {
		assert.equal(handlers.agent_before_settle, undefined, "no stop check");
		assert.equal(commands.formwork, undefined, "no command");
		assert.deepEqual(tools, []);
		writeFileSync("script.clj", "(defn f [x]\n  (let [unused 1]\n    x))\n");
		const note = await editTurn("script.clj", "1", () => writeFileSync("script.clj", "(defn f [x]\n  (let [unused 1]\n    x))\n\n(defn add [a b]\n  (+ a b)\n"));
		assert.match(note, /line 6: added `\)`/, "an edited Clojure file is still checked");
		if (kondo) assert.doesNotMatch(note, /unused binding/, "against its text before the edit: an old warning is not new");
		assert.equal(await toolTurn("bash", { command: "ls" }, "2"), "", "nothing else runs");
		break;
	}

	case "live-loop": {
		// the project's own watcher: a Babashka process that loads changed files and reports
		const home = join(dirname(ext), "..", "..");
		const reportSrc = join(home, "report", "src");
		const loopDir = join(process.env.FORMWORK_STATE_DIR, "loop");
		const watcher = spawn("bb", ["-cp", `src:${reportSrc}`, join(home, "test", "loop", "watcher.clj")], { stdio: "ignore" });
		try {
			for (let i = 0; ; i++) {
				const headers = existsSync(loopDir) ? readdirSync(loopDir).filter((f) => f.endsWith(".runtime.edn")) : [];
				if (headers.some((h) => readFileSync(join(loopDir, h), "utf8").includes(":watching"))) break;
				if (i > 200) throw new Error("the watcher did not start");
				await new Promise((r) => setTimeout(r, 50));
			}
			await fire("session_start", {});
			const failed = await editTurn(core, "1", () => write("(plus a b))"));
			assert.match(failed, /failed to load src\/demo\/core\.clj as you left it/, "the project's loader result, next to the edit");
			assert.match(failed, /Unable to resolve symbol: plus/);
			// the developer points at a place, from the project's own tool
			execFileSync("bb", ["-cp", reportSrc, "-e",
				"(require '[formwork.report :as r]) (r/pointed! {:file {:path \"src/demo/core.clj\" :line 4 :col 3}} {:via \"inspector\"})"]);
			assert.equal(await fire("before_agent_start", { messageType: "custom", prompt: "x" }), undefined, "not with a message an extension sends");
			const next = await fire("before_agent_start", { messageType: "user", prompt: "fix this" });
			assert.equal(next?.message?.customType, "formwork");
			assert.match(next.message.content, /src\/demo\/core\.clj:4:3, inside \(defn add …\)/, "with the user's next prompt");
			assert.equal(await fire("before_agent_start", { messageType: "user", prompt: "again" }), undefined, "once");
			const stop = await fire("agent_before_settle", { entries: [] });
			assert.equal(stop?.continue, true, "a failed load of the agent's own text: keep working, once");
			assert.match(stop.entries[0].content, /failed to load src\/demo\/core\.clj/);
			assert.equal(await fire("agent_before_settle", { entries: [] }), undefined, "not again in a row");
			await fire("agent_settled", { aborted: false });
			assert.match(await editTurn(core, "2", () => write("(+ a b))")), /loaded src\/demo\/core\.clj as you left it/);
			assert.equal(await fire("agent_before_settle", { entries: [] }), undefined, "fixed: the agent stops");
			// the session registry: noted at the start as a Pi session; a reload does not end it, quitting does
			const entry = join(loopDir, "sessions", "pi-session-1.edn");
			assert.match(readFileSync(entry, "utf8"), /:harness "pi"/, "the project's tools can see this session");
			await fire("session_shutdown", { reason: "reload" });
			assert.doesNotMatch(readFileSync(entry, "utf8"), /:ended-at/, "a reload is not the end");
			await fire("session_shutdown", { reason: "quit" });
			assert.match(readFileSync(entry, "utf8"), /:ended-at/, "quitting ends it");
		} finally {
			watcher.kill();
		}
		break;
	}

	case "bb-disappears":
		await fire("session_start", {});
		rmSync(process.env.FORMWORK_BB);
		assert.equal(await editTurn(core, "1", () => write("(+ a b)")), "", "nothing appended");
		assert.equal(await editTurn(core, "2"), "");
		assert.equal(notes.length, 1, "said once");
		assert.match(notes[0], /Babashka \(bb\) was not found/);
		break;
}
console.log(`  ${scenario}: ok`);
