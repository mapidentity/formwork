// What the patched inspector sends on Shift+click: {"type":"point","src":"file:line:col" split}.
//   node point.mjs ws://127.0.0.1:18080/dev/ws demo/ui/views.clj:41:6 [SESSION]
// With more than one agent session on the project the application asks which one: this prints
// them and exits 2; run it again with the chosen session's id.
const [url, src, session] = process.argv.slice(2);
const p = src.split(":"), col = +p.pop(), line = +p.pop();
const ws = new WebSocket(url);
ws.onopen = () => {
  ws.send(JSON.stringify({ type: "hello", role: "browser" }));
  ws.send(JSON.stringify({ type: "point", src: p.join(":"), line, col, ...(session ? { session } : {}) }));
};
ws.onmessage = (e) => {
  const m = JSON.parse(e.data);
  if (m.type === "point-result") { console.log(JSON.stringify(m)); process.exit(m.ok ? 0 : 1); }
  if (m.type === "choose-session") {
    console.log("Which agent session? Run again with one of these ids:");
    for (const s of m.sessions) console.log(`  ${s.session}  ${s.harness ?? "agent"}${s.label ? ` "${s.label}"` : ""}`);
    process.exit(2);
  }
};
setTimeout(() => { console.log("no answer"); process.exit(1); }, 5000);
