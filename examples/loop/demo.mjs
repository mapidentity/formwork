// The live loop, end to end, without a model: conj-2026 with examples/loop/conj-2026.patch
// running as the developer's application, a headless browser doing what the developer does in
// its inspector (Shift+click, choosing an agent), and formwork's hooks called exactly as Claude
// Code, Qwen Code and Pi call them, for agent sessions whose edits are scripted here.
//
//   node demo.mjs FORMWORK_LAUNCHER CHECKOUT_A CHECKOUT_B
//
// CHECKOUT_A and CHECKOUT_B: two conj-2026 checkouts with the patch applied (the second is a
// different application). Needs the Clojure CLI, and Playwright with Chromium (`npm install
// playwright && npx playwright install --only-shell chromium`, NODE_PATH pointing at it).
// Ports 18080-18082. It prints what each party sees, and exits non-zero if an expectation fails.
import { spawn, spawnSync } from "node:child_process";
import { readFileSync, writeFileSync, readdirSync, existsSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import assert from "node:assert/strict";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");
const [formwork, A, B] = process.argv.slice(2);
const views = (dir) => join(dir, "src/demo/ui/views.clj");
// a state directory of its own, shared by the applications and the hooks (as ~/.cache/formwork is
// when neither sets it), so that nothing from earlier runs counts
process.env.FORMWORK_STATE_DIR = mkdtempSync(join(tmpdir(), "formwork-demo-"));
const loopDir = join(process.env.FORMWORK_STATE_DIR, "loop");
const log = (who, text) => console.log(`\n[${who}] ${String(text ?? "(nothing)").replace(/\n/g, "\n    ")}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------ the developer's applications

const apps = [];
async function startApp(dir, port) {
	const before = new Set(existsSync(loopDir) ? readdirSync(loopDir) : []);
	const proc = spawn("clojure", ["-M:dev", "-e", "(user/start!)", "-e", "@(promise)"], {
		cwd: dir, env: { ...process.env, PORT: String(port) }, stdio: "ignore", detached: true,
	});
	apps.push(proc);
	for (let i = 0; i < 240; i++) {
		const fresh = existsSync(loopDir) ? readdirSync(loopDir).filter((f) => f.endsWith(".runtime.edn") && !before.has(f)) : [];
		if (fresh.some((f) => readFileSync(join(loopDir, f), "utf8").includes(":watching"))) {
			try { if ((await fetch(`http://127.0.0.1:${port}/`)).ok) return proc; } catch {}
		}
		await sleep(500);
	}
	throw new Error(`the application in ${dir} did not start`);
}
function stopApp(proc) {
	try { process.kill(-proc.pid, "SIGTERM"); } catch {}
}

// ------------------------------------------------------------------ agent sessions, as harnesses call formwork

function hook(dir, harness, event, label) {
	const r = spawnSync(formwork, ["hook", "--harness", harness], {
		cwd: dir, input: JSON.stringify({ cwd: dir, ...event }), encoding: "utf8",
		env: { ...process.env, ...(label ? { FORMWORK_SESSION_LABEL: label } : {}) },
	});
	if (r.status !== 0) throw new Error(`hook failed: ${r.stderr}`);
	return r.stdout.trim() ? JSON.parse(r.stdout) : {};
}
const session = (dir, harness, id, label) => ({
	start: () => hook(dir, harness, { hook_event_name: "SessionStart", session_id: id }, label),
	prompt: (text) => hook(dir, harness, { hook_event_name: "UserPromptSubmit", session_id: id, prompt: text }),
	// the agent's edit tool writes the file; the harness then runs the PostToolUse hook
	edit: (file, from, to) => {
		const text = readFileSync(file, "utf8");
		assert.ok(text.includes(from), `${from} in ${file}`);
		writeFileSync(file, text.replace(from, to));
		return hook(dir, harness, { hook_event_name: "PostToolUse", session_id: id, tool_name: "Edit", tool_input: { file_path: file } })
			?.hookSpecificOutput?.additionalContext;
	},
	stop: (active = false) => hook(dir, harness, { hook_event_name: "Stop", session_id: id, stop_hook_active: active }),
	end: () => hook(dir, harness, { hook_event_name: "SessionEnd", session_id: id }),
});
const context = (r) => r?.hookSpecificOutput?.additionalContext;

// ------------------------------------------------------------------ the developer in the browser

let browser;
async function inspectorPage(port) {
	const page = await browser.newPage();
	await page.addInitScript(() => localStorage.setItem("inspector", "1"));
	await page.goto(`http://127.0.0.1:${port}/`);
	await page.waitForFunction(() => document.querySelector(".insp-badge")?.classList.contains("on"));
	await sleep(500); // the dev socket connects
	return page;
}
// Shift+click on an element in inspect mode: the inspector sends "point"; returns the toast text,
// or the chooser's buttons when the application asks which agent
async function shiftClick(page, selector) {
	await page.waitForFunction(() => !document.querySelector(".insp-toast.show")); // the last one has gone
	await page.hover(selector);
	await page.click(selector, { modifiers: ["Shift"] });
	const what = await Promise.race([
		page.waitForSelector(".insp-pick button", { state: "visible", timeout: 5000 }).then(() => "pick"),
		page.waitForSelector(".insp-toast.show", { timeout: 5000 }).then(() => "toast"),
	]);
	if (what === "pick") return { choices: await page.$$eval(".insp-pick button", (bs) => bs.map((b) => b.textContent)) };
	return { toast: await page.textContent(".insp-toast") };
}
async function choose(page, text) {
	await page.waitForFunction(() => !document.querySelector(".insp-toast.show"));
	await page.click(`.insp-pick button:has-text("${text}")`);
	await page.waitForSelector(".insp-toast.show", { timeout: 5000 });
	return page.textContent(".insp-toast");
}

// ------------------------------------------------------------------ the scenarios

const original = { A: readFileSync(views(A), "utf8"), B: readFileSync(views(B), "utf8") };
try {
	browser = await chromium.launch();
	console.log("Starting the developer's application in A (port 18080) …");
	let appA = await startApp(A, 18080);
	const pageA = await inspectorPage(18080);

	// 1. no agent yet: the pointer waits for the first session
	log("browser A", "Shift+click on a recipe's difficulty dots, no agent session open");
	const waiting = await shiftClick(pageA, ".difficulty");
	log("browser A, toast", waiting.toast);
	assert.match(waiting.toast, /waiting for an agent session/);
	const cc = session(A, "claude-code", "cc-1", "layout");
	cc.start();
	const first = context(cc.prompt("make the dots larger"));
	log("claude-code cc-1, with the developer's message", first);
	assert.match(first, /demo\/ui\/views\.clj:\d+/);

	// 2. a second agent session: the developer chooses
	const pi = session(A, "pi", "pi-1", "tests");
	pi.start();
	log("browser A", "Shift+click again, two agent sessions open");
	const asked = await shiftClick(pageA, ".difficulty");
	log("browser A, chooser", asked.choices?.join("\n"));
	assert.equal(asked.choices?.length, 3, "two sessions and cancel");
	log("browser A, toast", await choose(pageA, "pi"));
	assert.equal(context(cc.prompt("anything new?")), undefined, "claude-code does not get it");
	const toPi = context(pi.prompt("what did I point at?"));
	log("pi pi-1, with the developer's message", toPi);
	assert.match(toPi, /demo\/ui\/views\.clj:\d+/);

	// 3. an untargeted pointer with two sessions (a tool that does not choose): nobody gets it
	spawnSync("bb", ["-cp", join(dirname(dirname(formwork)), "report", "src"), "-e",
		"(require '[formwork.report :as r]) (r/pointed! {:var \"demo.ui.views/rating\"} {:via \"repl\"})"],
		{ cwd: A, encoding: "utf8" });
	const held = cc.prompt("and now?");
	log("claude-code cc-1: for the model", context(held));
	log("claude-code cc-1: for the developer (systemMessage)", held.systemMessage);
	assert.equal(context(held), undefined);
	assert.match(held.systemMessage, /went to no agent/);
	assert.equal(context(pi.prompt("and now?")), undefined);

	// 4. the chosen agent edits: loaded; a broken edit: failed, Stop keeps it working; the fix: loaded
	let note = pi.edit(views(A), "[:div.difficulty {:title", "[:div.difficulty.big {:title");
	log("pi pi-1, after its edit", note);
	assert.match(note, /loaded src\/demo\/ui\/views\.clj as you left it/);
	note = pi.edit(views(A), "(for [i (range 3)]", "(for [i (rnage 3)]");
	log("pi pi-1, after a broken edit", note);
	assert.match(note, /failed to load src\/demo\/ui\/views\.clj as you left it/);
	const stop = pi.stop();
	log("pi pi-1, at Stop", stop.reason);
	assert.equal(stop.decision, "block");
	note = pi.edit(views(A), "(rnage 3)", "(range 3)");
	log("pi pi-1, after the fix", note);
	assert.match(note, /loaded src\/demo\/ui\/views\.clj as you left it/);
	assert.equal(pi.stop().decision, undefined, "fixed: it may stop");

	// 5. the developer edits the same file in their editor after the agent: not the agent's text
	note = pi.edit(views(A), "A clickable tag", "A clickable tag pill");
	writeFileSync(views(A), readFileSync(views(A), "utf8").replace("A clickable tag pill", "A clickable tag (developer)"));
	await sleep(2500); // the watcher loads the developer's text
	const after = context(pi.prompt("continue"));
	log("pi pi-1, after the developer's own edit", after);
	assert.match(after, /changed after your last edit \(not by your tools\)/);
	assert.doesNotMatch(after ?? "", /loaded src\/demo\/ui\/views\.clj as you left it/);

	// 6. the application restarts: an edit made while it was down is not claimed as loaded
	stopApp(appA);
	await sleep(1500);
	note = pi.edit(views(A), "A clickable tag (developer)", "A clickable tag, filtering");
	log("pi pi-1, edit while the application is down", note);
	assert.doesNotMatch(note ?? "", /loaded src\/demo\/ui\/views\.clj as you left it/);
	appA = await startApp(A, 18080);
	const restarted = context(pi.prompt("is it running my change?"));
	log("pi pi-1, after the restart", restarted);
	assert.match(restarted ?? "", /started watching after your last edit|has ended/);
	note = pi.edit(views(A), "A clickable tag, filtering", "A clickable tag; it filters");
	log("pi pi-1, next edit", note);
	assert.match(note, /loaded src\/demo\/ui\/views\.clj as you left it/);

	// 7. a second process of the same project: both report
	const appA2 = await startApp(A, 18082);
	note = pi.edit(views(A), "A clickable tag; it filters", "A clickable tag: it filters");
	log("pi pi-1, with two processes of the project running", note);
	assert.equal((note.match(/loaded src\/demo\/ui\/views\.clj as you left it/g) ?? []).length, 2);
	stopApp(appA2);

	// 8. another application (checkout B): its pointers and loads stay there
	const appB = await startApp(B, 18081);
	const pageB = await inspectorPage(18081);
	const ccB = session(B, "claude-code", "cc-b");
	ccB.start();
	log("browser B", "Shift+click, one agent session open in B");
	log("browser B, toast", (await shiftClick(pageB, ".difficulty")).toast);
	assert.equal(context(pi.prompt("anything from B?")), undefined, "A's sessions get nothing from B");
	assert.equal(context(cc.prompt("anything from B?")), undefined);
	const toB = context(ccB.prompt("what did I point at?"));
	log("claude-code cc-b, with the developer's message", toB);
	assert.match(toB, /demo\/ui\/views\.clj:\d+/);
	note = ccB.edit(views(B), "[:div.difficulty {:title", "[:div.difficulty.b {:title");
	log("claude-code cc-b, after its edit", note);
	assert.match(note, /loaded src\/demo\/ui\/views\.clj as you left it/);
	assert.equal((note.match(/loaded/g) ?? []).length, 1, "only B's application reports B's file");
	stopApp(appB);

	// 9. sessions end: the chooser offers who is left
	pi.end();
	log("browser A", "Shift+click after the Pi session ended");
	const one = await shiftClick(pageA, ".difficulty");
	log("browser A, toast", one.toast);
	assert.match(one.toast, /pointed out to claude-code "layout"/);
	assert.match(context(cc.prompt("again")), /demo\/ui\/views\.clj:\d+/);
	console.log("\nAll expectations held.");
} finally {
	await browser?.close();
	for (const p of apps) stopApp(p);
	writeFileSync(views(A), original.A);
	writeFileSync(views(B), original.B);
	rmSync(process.env.FORMWORK_STATE_DIR, { recursive: true, force: true });
}
