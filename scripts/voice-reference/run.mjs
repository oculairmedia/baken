// Reference-pack runner: drives a known-good PersonaPlex browser client in headless Chrome with a
// fixed WAV as a real-time virtual microphone and dumps a raw timestamped capture.
// Measures only: no page code, setting or service is changed (the init script only observes).
//
// usage: node run.mjs <call8443|handsfree8444> <mic.wav> <outdir> [--hold-s N] [--greeting-wait-s N]
//                     [--history <history.json>]
//   call8443       https://privdockge.tail0a0e5.ts.net:8443/  "Start conversation", wait for Alba's
//                  greeting to finish, then stream the WAV (manual-call control).
//   handsfree8444  https://privdockge.tail0a0e5.ts.net:8444/  "Tap to ask" (same path as a wake),
//                  stream the WAV as the utterance; the sidecar's Decide triage routes it, and an
//                  escalation opens the live call seeded with that utterance.
//   --history      handsfree8444 only: JSON list of WAV paths spoken (each as its own tap-to-ask
//                  turn inside the live call) BEFORE the final mic.wav; see README.
// Output: <outdir>/capture.json (events, wire, metadata), decoded.s16 / rendered.s16 (raw PCM at
// the page AudioContext rate). Summarise with trace.py.
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";
const require = createRequire(import.meta.url);
const PW = process.env.PLAYWRIGHT_CORE || "/mnt/edrive/PROJECTS/eliza/node_modules/playwright-core";
const { chromium } = require(PW);

const [kind, micWav, outDir, ...rest] = process.argv.slice(2);
const opt = (k, d) => { const i = rest.indexOf(k); return i >= 0 ? rest[i + 1] : d; };
const HOLD_S = +opt("--hold-s", 22);
const GREET_WAIT_S = +opt("--greeting-wait-s", 25);
const HOST = "privdockge.tail0a0e5.ts.net";
const URLS = { call8443: `https://${HOST}:8443/`, handsfree8444: `https://${HOST}:8444/?worker=caller` };
if (!URLS[kind]) { console.error("kind must be call8443 or handsfree8444"); process.exit(2); }
fs.mkdirSync(outDir, { recursive: true });
const here = path.dirname(new URL(import.meta.url).pathname);

const browser = await chromium.launch({
  executablePath: process.env.CHROME || "/usr/bin/google-chrome", headless: true,
  args: ["--autoplay-policy=no-user-gesture-required", `--host-resolver-rules=MAP ${HOST} 100.93.254.12`],
});
const ctx = await browser.newContext({ permissions: ["microphone"] });
// serve the WAVs to the page from the page's own origin so fetch() is same-origin
const files = new Map();
const serve = (p) => { const name = `/__ref_audio/${path.basename(p)}`; files.set(name, p); return name; };
await ctx.route("**/__ref_audio/*", (r) => {
  const p = files.get(new URL(r.request().url()).pathname);
  return p ? r.fulfill({ status: 200, contentType: "audio/wav", body: fs.readFileSync(p) }) : r.fulfill({ status: 404 });
});
await ctx.addInitScript({ path: path.join(here, "instrument.js") });
const page = await ctx.newPage();
const consoleLines = [];
page.on("console", (m) => { const t = m.text(); if (t.startsWith("[hf]") || m.type() === "error") consoleLines.push({ t: Date.now(), s: t.slice(0, 600) }); });
page.on("pageerror", (e) => consoleLines.push({ t: Date.now(), s: "PAGEERROR " + e.message }));

const wallNow = () => page.evaluate(() => performance.timeOrigin + performance.now());
const sleep = (ms) => page.waitForTimeout(ms);
const GAP_QUIET_S = +opt("--gap-quiet-s", 2.5);
const INTERRUPT = opt("--interrupt", null);            // barge-in WAV
const INTERRUPT_AT = +opt("--interrupt-at-24k", 48000); // rendered reply samples at 24 kHz
async function waitQuiet(ms, cap) {
  const dl = Date.now() + cap;
  while (Date.now() < dl) {
    const q = await page.evaluate((ms) => { const r = window.__ref; const lt = Math.max(r.text.at(-1)?.t ?? 0, r.mic.ended || 0,
      ...r.json.filter((j) => j.d.type === "helper").map((j) => j.t)); return performance.timeOrigin + performance.now() - lt > ms; }, ms);
    if (q) return true;
    await sleep(250);
  }
  runInfo.notes.push("waitQuiet cap reached"); return false;
}
async function maybeInterrupt() {
  if (!INTERRUPT) return;
  await page.evaluate(([u, n, after]) => window.__ref.armInterrupt(u, n, after), [serve(INTERRUPT), INTERRUPT_AT, runInfo.question_wall.lastVoiced]);
  await page.waitForFunction(() => window.__ref._arm?.mic, null, { timeout: 60000 }).catch(() => runInfo.notes.push("interrupt never fired"));
  runInfo.interrupt = await page.evaluate(() => { const a = window.__ref._arm; return { n24: a.n24, startF: a.startF, startT: a.startT, firedAt: a.firedAt, mic: a.mic }; });
}
const runInfo = { kind, url: URLS[kind], mic: micWav, started: new Date().toISOString(), notes: [] };

await page.goto(URLS[kind], { waitUntil: "load" });

if (kind === "call8443") {
  await page.click("text=Start conversation");
  // greeting: wait for the handshake, then for text tokens to start and go quiet for 2.5 s
  await page.waitForFunction(() => window.__ref.events.some((e) => e.kind === "handshake"), null, { timeout: 30000 });
  const tHs = await wallNow();
  const deadline = Date.now() + GREET_WAIT_S * 1000;
  let greeted = false;
  while (Date.now() < deadline) {
    const st = await page.evaluate(() => ({ n: window.__ref.text.length, last: window.__ref.text.at(-1)?.t ?? null, now: performance.timeOrigin + performance.now() }));
    if (st.n > 0 && st.now - st.last > 2500) { greeted = true; break; }
    await sleep(250);
  }
  runInfo.greeting = { observed: greeted, handshake_wall: tHs };
  if (!greeted) runInfo.notes.push("no greeting text observed within wait; question streamed anyway");
  // optional earlier turns (--history), each followed by GAP_QUIET_S of model quiet
  const history = opt("--history", null);
  const turns = history ? JSON.parse(fs.readFileSync(history, "utf8")) : [];
  runInfo.turns = [];
  for (const w of [...turns, micWav]) {
    if (runInfo.turns.length) await waitQuiet(GAP_QUIET_S * 1000, 60000);
    // the last turn returns at its last voiced sample when an interruption must be armed
    const last = w === micWav && INTERRUPT;
    const mic = await page.evaluate(([u, wait]) => window.__ref.play(u, wait), [serve(w), !last]);
    runInfo.turns.push({ wav: w, mic });
  }
  runInfo.question_wall = runInfo.turns.at(-1).mic;
  await maybeInterrupt();
  await sleep(HOLD_S * 1000);
} else {
  await page.waitForFunction(() => !!window.__hf);
  const history = opt("--history", null);
  const turns = history ? JSON.parse(fs.readFileSync(history, "utf8")) : [];
  // Turn 1 is always a tap-to-ask capture (the wake path without the phrase). Later turns are
  // spoken into the open live call.
  const all = [...turns, micWav];
  runInfo.turns = [];
  await page.evaluate(() => window.__hf.tapToSpeak());
  await page.waitForFunction(() => window.__hf.mode === "capturing", null, { timeout: 15000 });
  for (let i = 0; i < all.length; i++) {
    if (i > 0) {
      // wait until Alba has been quiet for 2.5 s inside the call before the next user turn
      const dl = Date.now() + 40000;
      while (Date.now() < dl) {
        const q = await page.evaluate(() => { const r = window.__ref; const lt = r.text.at(-1)?.t ?? 0; const now = performance.timeOrigin + performance.now();
          return { live: window.__hf.mode === "live", followup: window.__hf.mode === "followup", quiet: now - Math.max(lt, r.mic.ended || 0) > 2500 }; });
        if ((q.live && q.quiet) || q.followup) break;   // in-call turn, or the direct route's follow-up window
        await sleep(250);
      }
    }
    const mic = await page.evaluate((u) => window.__ref.play(u), serve(all[i]));
    runInfo.turns.push({ wav: all[i], mic });
    if (i === 0) {
      await page.waitForFunction(() => window.__hf.log.some((e) => e.kind === "triage"), null, { timeout: 30000 }).catch(() => runInfo.notes.push("no triage event in 30 s"));
      const tri = await page.evaluate(() => window.__hf.log.find((e) => e.kind === "triage"));
      if (tri?.route === "escalate") await page.waitForFunction(() => window.__hf.mode === "live", null, { timeout: 20000 }).catch(() => runInfo.notes.push("call never went live"));
    }
  }
  runInfo.question_wall = runInfo.turns.at(-1).mic;
  await maybeInterrupt();
  await sleep(HOLD_S * 1000);
  runInfo.hf_mode_before_end = await page.evaluate(() => window.__hf.mode);
  await page.evaluate(() => window.__hf.endNow && window.__hf.endNow());
  await sleep(800);
  runInfo.hf_log = await page.evaluate(() => window.__hf.log);
}

const dump = await page.evaluate(() => window.__ref.dump());
fs.writeFileSync(path.join(outDir, "decoded.s16"), Buffer.from(dump.decodedPcm, "base64"));
fs.writeFileSync(path.join(outDir, "rendered.s16"), Buffer.from(dump.renderedPcm, "base64"));
delete dump.decodedPcm; delete dump.renderedPcm;
runInfo.ended = new Date().toISOString();
runInfo.userAgent = await page.evaluate(() => navigator.userAgent);
fs.writeFileSync(path.join(outDir, "capture.json"), JSON.stringify({ run: runInfo, ...dump, console: consoleLines }, null, 1));
await browser.close();
console.log(JSON.stringify({ ok: true, outDir, decoded_frames: dump.decodedMeta.length, rendered_frames: dump.renderedMeta.length, text_tokens: dump.text.length }));
