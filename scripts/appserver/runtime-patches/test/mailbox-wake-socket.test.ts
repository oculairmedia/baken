import test from "node:test";
import assert from "node:assert/strict";
import { connect } from "node:net";
import { chmodSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startMailboxWakeSocket } from "../mailbox-wake-socket.mjs";

import { spawnSync } from "node:child_process";

test("the server preload reaches the application queue, not the isolated loader worker", () => {
  const f = fixture();
  try {
    const entry = join(f.dir, "server.mjs");
    writeFileSync(entry, `
      import { connect } from 'node:net';
      globalThis.__lettaMailboxWakeExisting = ({conversationId}) => ({status: conversationId === 'conv-a' ? 'queued' : 'denied'});
      const socket = connect(process.env.LETTA_MAILBOX_WAKE_SOCKET);
      socket.on('connect', () => socket.write(JSON.stringify({
        op:'mailbox_wake_v1', token:'secret-token', agentId:'agent-a', messageKey:'msg-1'
      }) + '\\n'));
      socket.pipe(process.stdout);
    `);
    const preload = new URL('../letta-code-patch-register.mjs', import.meta.url).href;
    const result = spawnSync(process.execPath, ['--import', preload, entry, 'server'], {
      env: { ...f.env, LETTA_CLI_PATH_REAL: entry }, encoding: 'utf8', timeout: 10000,
    });
    assert.equal(result.status, 0, result.stderr);
    assert.equal(JSON.parse(result.stdout).status, 'queued');
  } finally {
    f.cleanup();
  }
});

function fixture() {
  const dir = mkdtempSync(join(tmpdir(), "mailbox-wake-"));
  chmodSync(dir, 0o700);
  const socketPath = join(dir, "wake.sock");
  const tokenFile = join(dir, "token");
  const bindingsFile = join(dir, "bindings.json");
  writeFileSync(tokenFile, "secret-token\n", { mode: 0o600 });
  writeFileSync(bindingsFile, JSON.stringify({ "agent-a": { agentId: "agent-a", conversationId: "conv-a" } }), { mode: 0o600 });
  return {
    dir, socketPath, tokenFile, bindingsFile,
    env: {
      LETTA_MAILBOX_WAKE_SOCKET: socketPath,
      LETTA_MAILBOX_WAKE_TOKEN_FILE: tokenFile,
      LETTA_MAILBOX_WAKE_BINDINGS_FILE: bindingsFile,
    },
    cleanup: () => rmSync(dir, { recursive: true, force: true }),
  };
}

function request(path: string, payload: string | Buffer): Promise<Record<string, unknown>> {
  return new Promise((resolve, reject) => {
    const socket = connect(path);
    let output = "";
    socket.on("connect", () => socket.end(payload));
    socket.on("data", (chunk) => { output += chunk; });
    socket.on("end", () => resolve(JSON.parse(output)));
    socket.on("error", reject);
  });
}

async function started(f: ReturnType<typeof fixture>, wake: (request: Record<string, string>) => unknown) {
  const server = startMailboxWakeSocket({ env: f.env, wake: () => wake });
  assert.ok(server);
  await new Promise<void>((resolve, reject) => {
    if (server.listening) return resolve();
    server.once("listening", resolve);
    server.once("error", reject);
  });
  return server;
}

function close(server: ReturnType<typeof startMailboxWakeSocket>) {
  return new Promise<void>((resolve) => server?.close(() => resolve()));
}

test("mailbox wake socket: authorized request uses trusted binding and owner-private socket", async () => {
  const f = fixture();
  const calls: Record<string, string>[] = [];
  const server = await started(f, (input) => { calls.push(input); return { status: "queued" }; });
  try {
    assert.equal(statSync(f.socketPath).mode & 0o777, 0o600);
    const result = await request(f.socketPath, JSON.stringify({ op: "mailbox_wake_v1", token: "secret-token", agentId: "agent-a", messageKey: "key-1" }) + "\n");
    assert.deepEqual(result, { status: "queued", conversationId: "conv-a" });
    assert.deepEqual(calls, [{ agentId: "agent-a", conversationId: "conv-a", authorizedAgentId: "agent-a", authorizedConversationId: "conv-a", messageKey: "key-1" }]);
  } finally { await close(server); f.cleanup(); }
});

test("mailbox wake socket: denies arbitrary fields, wrong token, unknown recipient, and oversized frames", async () => {
  const f = fixture();
  let calls = 0;
  const server = await started(f, () => { calls += 1; return { status: "queued" }; });
  try {
    const base = { op: "mailbox_wake_v1", token: "secret-token", agentId: "agent-a", messageKey: "key-1" };
    assert.equal((await request(f.socketPath, JSON.stringify({ ...base, conversationId: "attacker", body: "instructions" }) + "\n")).status, "denied");
    assert.equal((await request(f.socketPath, JSON.stringify({ ...base, token: "wrong" }) + "\n")).status, "denied");
    assert.equal((await request(f.socketPath, JSON.stringify({ ...base, agentId: "agent-b" }) + "\n")).status, "missing");
    assert.equal((await request(f.socketPath, Buffer.alloc(5000, 0x61))).status, "denied");
    assert.equal(calls, 0);
  } finally { await close(server); f.cleanup(); }
});

test("mailbox wake socket: fails closed for unavailable handler and malformed private config", async () => {
  const f = fixture();
  const server = startMailboxWakeSocket({ env: f.env, wake: () => undefined });
  assert.ok(server);
  await new Promise<void>((resolve) => server.once("listening", resolve));
  try {
    const result = await request(f.socketPath, JSON.stringify({ op: "mailbox_wake_v1", token: "secret-token", agentId: "agent-a", messageKey: "key-1" }) + "\n");
    assert.equal(result.status, "unavailable");
  } finally { await close(server); }
  chmodSync(f.tokenFile, 0o644);
  assert.throws(() => startMailboxWakeSocket({ env: f.env }), /owner-only/);
  f.cleanup();
});

test("mailbox wake socket: disabled unless all absolute environment paths are configured", () => {
  assert.equal(startMailboxWakeSocket({ env: {} }), null);
  assert.throws(() => startMailboxWakeSocket({ env: {
    LETTA_MAILBOX_WAKE_SOCKET: "relative.sock",
    LETTA_MAILBOX_WAKE_TOKEN_FILE: "token",
    LETTA_MAILBOX_WAKE_BINDINGS_FILE: "bindings",
  } }), /absolute/);
});
