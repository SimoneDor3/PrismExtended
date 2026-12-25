// S0.6: the approved mockups as reference PNGs at 1280x800, for the UI reviewer and the render tests.
// D-019: each screen is opened by its #address, each state and theme reached by clicking its review-toolbar
// button; the toolbar and notes are hidden by CSS injected here only, so the mockups stay as approved.
// Drives headless Edge over the DevTools protocol (Node 22+'s own WebSocket): no dependencies.
//   node desktop-rust/scripts/render-mockups.mjs [--out <dir>]
// Writes <screen>-<state>-<theme>.png, system.png, index.json and ../compare.html (gitignored).
import { spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const repo = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const design = join(repo, "product-desktop/design");
const outArg = process.argv.indexOf("--out");
if (outArg > 0 && !process.argv[outArg + 1]) throw new Error("--out needs a folder");
const out = outArg > 0 ? resolve(process.argv[outArg + 1]) : join(repo, "desktop-rust/app/tests/mockups");
const W = 1280, H = 800;

// The screens: every design/<screen>.md whose Mockup field names a page and an #address.
const screens = readdirSync(design).filter(f => f.endsWith(".md")).flatMap(f => {
  const m = readFileSync(join(design, f), "utf8").match(/^\| Mockup \| `?design\/([\w-]+\.html)(?:#([\w-]+))?`? \|/m);
  return m ? [{ name: f.slice(0, -3), page: m[1], anchor: m[2] }] : [];
});
if (!screens.length) throw new Error("no Mockup fields found in " + design);

const CAPTURE_CSS = `#bar, .notes { display: none !important; }
html, body { margin: 0 !important; padding: 0 !important; }
/* pinned to the view's corner: the shot stays inside the 1280x800 view (beyond it, headless Edge can tile the layer) */
.win { position: fixed !important; inset: 0 auto auto 0 !important; transform: none !important; margin: 0 !important; border-radius: 0 !important; box-shadow: none !important; }
/* still frames: a paused animation stops wherever it got to, so none at all */
*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`;

const edge = [process.env.EDGE, "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe", "C:/Program Files/Microsoft/Edge/Application/msedge.exe"]
  .find(p => p && existsSync(p));
if (!edge) throw new Error("Microsoft Edge not found (set EDGE to its msedge.exe)");
const profile = mkdtempSync(join(tmpdir(), "prism-mockups-"));
const browser = spawn(edge, ["--headless=new", "--disable-gpu", "--hide-scrollbars", "--no-first-run", "--force-device-scale-factor=1",
  "--num-raster-threads=1", "--run-all-compositor-stages-before-draw", // same pixels every run
  "--remote-debugging-port=0", `--user-data-dir=${profile}`, `--window-size=${W},${H}`, "about:blank"], { stdio: "ignore" });
let browserError;
browser.on("error", e => { browserError = e; });

const sleep = ms => new Promise(r => setTimeout(r, ms));
let ws, seq = 0;
const pending = new Map();
let step = "";
const cdp = (method, params = {}) => new Promise((ok, fail) => {
  const id = ++seq;
  const t = setTimeout(() => { pending.delete(id); fail(new Error(`${step}: ${method} took over 20 s`)); }, 20000);
  pending.set(id, { ok: v => { clearTimeout(t); ok(v); }, fail: e => { clearTimeout(t); fail(e); } });
  ws.send(JSON.stringify({ id, method, params }));
});
const js = async expr => {
  const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true });
  if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
  return r.result.value;
};
// Fonts loaded, images decoded, two frames painted.
const settled = () => js(`(async () => { await document.fonts.ready;
  await Promise.all([...document.images].map(i => Promise.race([i.decode().catch(() => {}), new Promise(r => setTimeout(r, 2000))])));
  await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))); })()`);
async function open(url) {
  await cdp("Page.navigate", { url: "about:blank" });
  await cdp("Page.navigate", { url });
  for (let i = 0; i < 100 && (await js("document.readyState")) !== "complete"; i++) await sleep(50);
  await js(`document.head.insertAdjacentHTML("beforeend", ${JSON.stringify(`<style>${CAPTURE_CSS}</style>`)})`);
  await settled();
}
const png = async (file, clip) => writeFileSync(join(out, file), Buffer.from((await cdp("Page.captureScreenshot", { format: "png", clip, captureBeyondViewport: clip.height > H })).data, "base64"));
const esc = s => String(s).replace(/[&<>"]/g, c => `&#${c.charCodeAt(0)};`);
const slug = s => s.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");

try {
  let port;
  for (let i = 0; i < 100 && !port; i++) {
    await sleep(100);
    try { port = readFileSync(join(profile, "DevToolsActivePort"), "utf8").split("\n")[0]; } catch {}
  }
  if (!port) throw new Error("Edge did not open its DevTools port" + (browserError ? ": " + browserError.message : ""));
  const target = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find(t => t.type === "page");
  ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((ok, fail) => { ws.onopen = ok; ws.onerror = fail; });
  ws.onmessage = e => {
    const m = JSON.parse(e.data), p = pending.get(m.id);
    if (!p) return;
    pending.delete(m.id);
    m.error ? p.fail(new Error(m.error.message)) : p.ok(m.result);
  };
  await cdp("Page.enable");
  await cdp("Emulation.setDeviceMetricsOverride", { width: W, height: H, deviceScaleFactor: 1, mobile: false });

  // Only what an earlier run wrote is replaced, so a mistaken --out never empties another folder.
  mkdirSync(out, { recursive: true });
  for (const f of readdirSync(out)) if (f.endsWith(".png") || f === "index.json") rmSync(join(out, f));
  const index = {};
  for (const s of screens) {
    const url = pathToFileURL(join(design, s.page)).href + (s.anchor ? "#" + s.anchor : "");
    step = s.name;
    await open(url);
    if (!s.anchor) { // the design system sheet: the whole page
      const { cssContentSize: c } = await cdp("Page.getLayoutMetrics");
      await png("system.png", { x: 0, y: 0, width: W, height: Math.ceil(c.height), scale: 1 });
      index["system.png"] = { md: `design/${s.name}.md`, mockup: `design/${s.page}` };
      continue;
    }
    if ((await js("location.hash.slice(1)")) !== s.anchor || !(await js(`!!document.querySelector("#bar [data-s='${s.anchor}'].on")`)))
      throw new Error(`${s.page}#${s.anchor}: the mockup has no such screen`);
    // Themes the mockup offers for this screen (D-019: only those); otherwise the one it shows.
    // (#bar is hidden for the capture, so ask the switch itself whether this screen shows it.)
    const themes = await js(`(() => { const t = document.getElementById("themes");
      return t && t.style.display !== "none" ? [...t.querySelectorAll("[data-th]")].map(b => b.dataset.th) : []; })()`);
    for (const theme of themes.length ? themes : [null]) {
      if (theme) await js(`[...document.querySelectorAll("#themes [data-th]")].find(b => b.dataset.th === ${JSON.stringify(theme)}).click()`);
      const states = await js(`[...document.querySelectorAll("#states [data-st]")].map(b => b.dataset.st)`);
      if (!states.length) throw new Error(`${s.page}#${s.anchor}: no states`);
      for (const st of states) {
        step = `${s.name} ${st} ${theme || ""}`;
        await js(`[...document.querySelectorAll("#states [data-st]")].find(b => b.dataset.st === ${JSON.stringify(st)}).click()`);
        await settled();
        const r = await js(`(() => { const w = document.getElementById("win"); const r = w.getBoundingClientRect();
          return { x: r.x, y: r.y, width: r.width, height: r.height, theme: w.className.includes("light") ? "light" : "dark" }; })()`);
        if (r.x || r.y || Math.round(r.width) !== W || Math.round(r.height) !== H) throw new Error(`${s.name} ${st}: window at ${r.x},${r.y} is ${r.width}x${r.height}, not 0,0 ${W}x${H}`);
        const t = slug(theme || r.theme), file = `${s.name}-${slug(st)}-${t}.png`;
        if (index[file]) throw new Error(`${file}: two states capture to the same file`);
        await png(file, { x: 0, y: 0, width: W, height: H, scale: 1 });
        index[file] = { md: `design/${s.name}.md`, mockup: `design/${s.page}#${s.anchor}`, state: st, theme: t };
      }
    }
  }
  writeFileSync(join(out, "index.json"), JSON.stringify(index, null, 2) + "\n");
  // Side by side, at 1:1: the Rune render (tests/renders/, from S0.2 on) beside its mockup.
  const rows = Object.entries(index).map(([f, v]) => `<h2>${esc(f)} <small>${esc(v.md)}${v.state ? " · " + esc(v.state) : ""}</small></h2>
<div class="pair"><img src="renders/${esc(f)}" alt="not rendered yet"><img src="mockups/${esc(f)}" alt=""></div>`).join("\n");
  writeFileSync(join(out, "../compare.html"), `<!doctype html><meta charset="utf-8"><title>Prism Desktop: render | mockup</title>
<style>body{font:14px system-ui;margin:16px;background:#222;color:#ddd}.pair{display:flex;gap:16px;overflow-x:auto}.pair img{flex:none;outline:1px solid #555}small{color:#999;font-weight:400}</style>
<h1>Rune render (left) | approved mockup (right)</h1>\n${rows}\n`);
  console.log(`${Object.keys(index).length} reference PNGs in ${out}`);
} finally {
  ws?.close();
  browser.kill();
  await sleep(500);
  try { rmSync(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }); } catch {} // never hide the run's own error
}
