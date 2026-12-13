// parens-to-production with the local patch: the developer's application already runs
// (FORMWORK_STATE_DIR shared with this script). A headless browser uses the project's own
// overlay; formwork's hooks are called as the harnesses call them.
//   FORMWORK_STATE_DIR=… node demo-p2p.mjs FORMWORK_LAUNCHER CHECKOUT
import { spawnSync } from "node:child_process";
import { readFileSync, writeFileSync, readdirSync, existsSync } from "node:fs";
import { join } from "node:path";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
const require = createRequire(import.meta.url);
const { chromium } = require("playwright");
const [formwork, dir] = process.argv.slice(2);
const views = join(dir, "src/myapp/web/views.clj");
const markdown = join(dir, "src/myapp/web/markdown.clj");
const original = { views: readFileSync(views, "utf8"), markdown: readFileSync(markdown, "utf8") };
const log = (who, text) => console.log(`\n[${who}] ${String(text ?? "(nothing)").replace(/\n/g, "\n    ")}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function hook(harness, event, label) {
	const r = spawnSync(formwork, ["hook", "--harness", harness], {
		cwd: dir, input: JSON.stringify({ cwd: dir, ...event }), encoding: "utf8",
		env: { ...process.env, ...(label ? { FORMWORK_SESSION_LABEL: label } : {}) },
	});
	if (r.status !== 0) throw new Error(`hook failed: ${r.stderr}`);
	return r.stdout.trim() ? JSON.parse(r.stdout) : {};
}
const session = (harness, id, label) => ({
	start: () => hook(harness, { hook_event_name: "SessionStart", session_id: id }, label),
	prompt: (text) => hook(harness, { hook_event_name: "UserPromptSubmit", session_id: id, prompt: text }),
	edit: (file, from, to) => {
		const text = readFileSync(file, "utf8");
		assert.ok(text.includes(from), `${from} in ${file}`);
		writeFileSync(file, text.replace(from, to));
		return hook(harness, { hook_event_name: "PostToolUse", session_id: id, tool_name: "Edit", tool_input: { file_path: file } })
			?.hookSpecificOutput?.additionalContext;
	},
	stop: () => hook(harness, { hook_event_name: "Stop", session_id: id, stop_hook_active: false }),
	end: () => hook(harness, { hook_event_name: "SessionEnd", session_id: id }),
});
const context = (r) => r?.hookSpecificOutput?.additionalContext;

// sessions left registered by an earlier, interrupted run end first (through the hook)
const sdir = join(process.env.FORMWORK_STATE_DIR, "loop", "sessions");
for (const f of existsSync(sdir) ? readdirSync(sdir) : []) {
	const id = readFileSync(join(sdir, f), "utf8").match(/:session "([^"]+)"/)?.[1];
	if (id) hook("claude-code", { hook_event_name: "SessionEnd", session_id: id });
}
const run = Date.now().toString(36);
let browser;
try {
	browser = await chromium.launch();
	const page = await browser.newPage();
	await page.addInitScript(() => localStorage.setItem("myapp-inspector", "1"));
	await page.goto("http://127.0.0.1:3000/");
	await page.waitForFunction(() => document.querySelector(".fy-insp-badge")?.classList.contains("on")
		&& !document.querySelector(".fy-insp-badge")?.classList.contains("disconnected"));
	const target = 'h2:has-text("Get started")';
	const shiftClick = async () => {
		await page.waitForFunction(() => !document.querySelector(".fy-insp-toast.show"));
		await page.hover(target);
		await page.click(target, { modifiers: ["Shift"] });
		const what = await Promise.race([
			page.waitForSelector(".fy-insp-pick.show", { timeout: 5000 }).then(() => "pick"),
			page.waitForSelector(".fy-insp-toast.show", { timeout: 5000 }).then(() => "toast"),
		]);
		if (what === "pick") return { choices: await page.$$eval(".fy-insp-pick button", (bs) => bs.map((b) => b.textContent)) };
		return { toast: await page.textContent(".fy-insp-toast") };
	};

	log("browser", "Shift+click on \"Get started\", no agent session open");
	const waiting = await shiftClick();
	log("browser, toast", waiting.toast);
	assert.match(waiting.toast, /waiting for an agent session/);
	const cc = session("claude-code", `cc-${run}`, "copy");
	cc.start();
	const first = context(cc.prompt("shorten this heading"));
	log("claude-code cc-1, with the developer's message", first);
	assert.match(first, /src\/myapp\/web\/views\.clj:288/);

	const pi = session("pi", `pi-${run}`, "layout");
	pi.start();
	log("browser", "Shift+click again, two agent sessions open");
	const asked = await shiftClick();
	log("browser, chooser", asked.choices?.join("\n"));
	assert.equal(asked.choices?.length, 3);
	await page.waitForFunction(() => !document.querySelector(".fy-insp-toast.show"));
	await page.click('.fy-insp-pick button:has-text("claude-code")');
	await page.waitForSelector(".fy-insp-toast.show");
	log("browser, toast", await page.textContent(".fy-insp-toast"));
	assert.equal(context(pi.prompt("anything?")), undefined);
	assert.match(context(cc.prompt("and this one")), /views\.clj:288/);

	// a view namespace: the project's tools.reader load (element metadata), through report/load!
	const H = "[:h2.text-2xl.font-semibold.text-text-primary.mb-4 (t locale :home/get-started)]";
	const H2 = "[:h2.text-2xl.font-semibold.text-text-primary.mb-4.tracking-tight (t locale :home/get-started)]";
	let note = cc.edit(views, H, H2);
	log("claude-code cc-1, after editing the view namespace", note);
	assert.match(note, /loaded src\/myapp\/web\/views\.clj as you left it/);
	const html = await (await fetch("http://127.0.0.1:3000/")).text();
	const live = /<h2 class="[^"]*tracking-tight/.test(html);
	log("the running page", live ? "the heading has the new class" : "still the old heading");
	assert.ok(live);
	note = cc.edit(views, H2, H2.replace("(t locale", "(t locael"));
	log("claude-code cc-1, after a broken edit", note);
	assert.match(note, /failed to load src\/myapp\/web\/views\.clj as you left it/);
	log("claude-code cc-1, at Stop", cc.stop().reason);
	note = cc.edit(views, H2.replace("(t locale", "(t locael"), H2);
	log("claude-code cc-1, after the fix", note);
	assert.match(note, /loaded src\/myapp\/web\/views\.clj as you left it/);
	assert.equal(cc.stop().decision, undefined);

	// a namespace that is not a view: plain load-file, through report/load!
	note = pi.edit(markdown, "(ns myapp.web.markdown", "(ns myapp.web.markdown\n  ;; formwork demo\n");
	log("pi pi-1, after editing a non-view namespace", note);
	assert.match(note, /loaded src\/myapp\/web\/markdown\.clj as you left it/);

	// the developer's own edit after the agent's
	cc.edit(views, H2, H2.replace(".tracking-tight", ".tracking-wide"));
	writeFileSync(views, readFileSync(views, "utf8").replace(".tracking-wide (t locale", ".tracking-normal (t locale"));
	await sleep(2500);
	const after = context(cc.prompt("continue"));
	log("claude-code cc-1, after the developer's edit", after);
	assert.match(after, /changed after your last edit \(not by your tools\)/);

	pi.end(); cc.end();
	console.log("\nAll expectations held.");
} finally {
	await browser?.close();
	writeFileSync(views, original.views);
	writeFileSync(markdown, original.markdown);
}
