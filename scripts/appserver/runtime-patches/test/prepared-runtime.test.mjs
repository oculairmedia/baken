import assert from "node:assert/strict";
import { spawn, execFileSync } from "node:child_process";
import { randomBytes } from "node:crypto";
import { once } from "node:events";
import { cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { preparedSummary } from "../letta-code-patch-loader.mjs";

const REGISTER = new URL("../letta-code-patch-register.mjs", import.meta.url).href;
const PREPARE = fileURLToPath(new URL("../prepare-desktop.mjs", import.meta.url));
const READY_MS = 30_000;

async function ready(port) {
  try {
    const response = await fetch("http://127.0.0.1:" + port + "/readyz", {
      redirect: "error",
      signal: AbortSignal.timeout(1000),
    });
    await response.body?.cancel();
    return response.ok;
  } catch {
    return false;
  }
}

async function elapsedUntilReady(child, start) {
  let output = "";
  const collect = chunk => { output = (output + chunk.toString()).slice(-8192); };
  child.stdout.on("data", collect);
  child.stderr.on("data", collect);
  while (performance.now() - start < READY_MS) {
    assert.equal(child.exitCode, null, "App Server exited before readiness");
    const port = output.match(/Listening on ws:\/\/(?:127\.0\.0\.1|localhost):([1-9]\d*)\b/)?.[1];
    if (port && await ready(port)) return Math.round(performance.now() - start);
    await sleep(50);
  }
  throw new Error("App Server did not become ready within 30 seconds");
}

async function startup(root, entry, summary) {
  const home = mkdtempSync(join(root, "home-"));
  const backend = join(home, "scratch");
  mkdirSync(backend);
  const token = join(backend, "ws-token");
  writeFileSync(token, randomBytes(32).toString("hex"), { mode: 0o600 });
  const env = {
    PATH: process.env.PATH, HOME: home, LETTA_CONFIG_DIR: join(home, ".letta"),
    LETTA_LOCAL_BACKEND_DIR: backend, LETTA_LOCAL_BACKEND_EXPERIMENTAL: "1",
  };
  if (summary) {
    env.LETTA_CLI_PATH_REAL = entry;
    env.LETTA_PATCH_STATUS_FILE = join(home, "status");
    env.NODE_OPTIONS = "--import=" + REGISTER;
  }
  const start = performance.now();
  const child = spawn(process.execPath, [
    entry, "server", "--backend", "local", "--listen", "ws://127.0.0.1:0",
    "--ws-auth", "capability-token", "--ws-token-file", token,
  ], { cwd: home, env, stdio: ["ignore", "pipe", "pipe"] });
  const closed = once(child, "close");
  try {
    const elapsed = await elapsedUntilReady(child, start);
    if (summary) assert.equal(readFileSync(env.LETTA_PATCH_STATUS_FILE, "utf8").trim(), summary);
    return elapsed;
  } finally {
    child.kill();
    const force = setTimeout(() => child.kill("SIGKILL"), 3000);
    try { await closed; } finally { clearTimeout(force); }
  }
}

test("prepared runtime starts within the host budget and verifies its patch set", async () => {
  const root = mkdtempSync(join(tmpdir(), "baken-boot-"));
  try {
    const modules = join(root, "node_modules");
    cpSync(join(process.env.RUNNER_TEMP, "pinned", "node_modules"), modules, { recursive: true });
    const entry = join(modules, "@letta-ai", "letta-code", "letta.js");
    assert.equal(preparedSummary(readFileSync(entry, "utf8")), null);
    const baseline = await startup(root, entry, null);
    execFileSync(process.execPath, [PREPARE], { cwd: root });
    const staged = readFileSync(entry, "utf8");
    const summary = preparedSummary(staged);
    assert.match(summary, /applied=[1-9]\d* skipped=0/);
    assert.throws(() => preparedSummary("corrupt" + staged), /do not match/);
    assert.throws(() => preparedSummary(staged.replace(/"loader":"\w+"/, '"loader":"wrong"')), /do not match/);
    const first = await startup(root, entry, summary);
    const second = await startup(root, entry, summary);
    console.log({ baselineMs: baseline, firstMs: first, secondMs: second, summary });
    assert.ok(second <= 2 * baseline, "warm start exceeds twice the unpatched time");
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
