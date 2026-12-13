// What the patched inspector sends on Shift+click: {"type":"point","src":"file:line:col" split}.
// node point.mjs ws://127.0.0.1:18080/dev/ws demo/views.clj:19:8
const [url, src] = process.argv.slice(2);
const p = src.split(":"), col = +p.pop(), line = +p.pop();
const ws = new WebSocket(url);
ws.onopen = () => {
  ws.send(JSON.stringify({ type: "hello", role: "browser" }));
  ws.send(JSON.stringify({ type: "point", src: p.join(":"), line, col }));
};
ws.onmessage = (e) => {
  const m = JSON.parse(e.data);
  if (m.type === "point-result") { console.log(JSON.stringify(m)); process.exit(m.ok ? 0 : 1); }
};
setTimeout(() => { console.log("no answer"); process.exit(1); }, 5000);
