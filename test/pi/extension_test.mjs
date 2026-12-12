// The Pi extension, driven through Pi's extension API with a stand-in for Pi (no model, no Pi
// process): which handlers it registers, what it appends to tool results, how it behaves when
// Babashka is missing or disappears, and that settings changed during a session apply.
//
//   node test/pi/extension_test.mjs            (bb on PATH; Pi installed globally with npm)
//   PI_PACKAGE=/path/to/pi-coding-agent node test/pi/extension_test.mjs
//
// Loads the extension the way Pi does (jiti, with Pi's typebox). Skips when Pi is not found.
import { execFileSync, spawnSync } from "node:child_process";
import { copyFileSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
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
		copyFileSync(bb, join(tmp, "bb-copy"));
		run("bb-disappears", project, { FORMWORK_BB: join(tmp, "bb-copy") });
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
const notes = [];
const commands = {};
const messages = [];
const pi = {
	on: (e, h) => (handlers[e] ??= []).push(h),
	registerTool: (t) => tools.push(t.name),
	registerCommand: (name, c) => (commands[name] = c),
	sendMessage: (m) => messages.push(m.content),
};
const ctx = { cwd: process.cwd(), hasUI: true, ui: { notify: (m, t) => notes.push(`${t}: ${m}`) }, signal: undefined };
const mod = await createJiti(import.meta.url, { alias: { typebox: piRequire.resolve("typebox") } }).import(ext);
(mod.default ?? mod)(pi);

const fire = async (e, ev) => {
	let r;
	for (const h of handlers[e] ?? []) r = (await h(ev, ctx)) ?? r;
	return r;
};
// one assistant turn with one edit of `path`; what the extension appended to its result
const editTurn = async (path, id) => {
	await fire("turn_start", {});
	await fire("message_end", { message: { role: "assistant", content: [{ type: "toolCall" }] } });
	await fire("tool_call", { toolName: "edit", input: { path }, toolCallId: id });
	const r = await fire("tool_result", { toolName: "edit", input: { path }, isError: false, content: [{ type: "text", text: "ok" }], toolCallId: id });
	return (r?.content ?? []).slice(1).map((c) => c.text).join("\n");
};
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
		write("(+ a b)");
		assert.match(await editTurn(core, "1"), /line 4: added `\)`/, "a repair is reported");
		assert.ok(readFileSync(core, "utf8").endsWith("(+ a b))\n"), "and written");
		// .formwork.edn asks for automatic verification: not followed until trusted
		writeFileSync(".formwork.edn", '{:verify {:auto :batch} :test {:command ["sh" "-c" "echo Ran 1 tests containing 1 assertions.; echo 0 failures, 0 errors."]}}\n');
		await fire("agent_start", {});
		write("(- a b))");
		assert.equal(await editTurn(core, "2"), "", "untrusted: no test run");
		execFileSync(launcher, ["trust"], { encoding: "utf8" });
		await fire("agent_start", {});
		write("(* a b))");
		assert.match(await editTurn(core, "3"), /Tests were run automatically/, "trusted: applies from the next prompt");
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

	case "bb-disappears":
		await fire("session_start", {});
		rmSync(process.env.FORMWORK_BB);
		write("(+ a b)");
		assert.equal(await editTurn(core, "1"), "", "nothing appended");
		assert.equal(await editTurn(core, "2"), "");
		assert.equal(notes.length, 1, "said once");
		assert.match(notes[0], /Babashka \(bb\) was not found/);
		break;
}
console.log(`  ${scenario}: ok`);
