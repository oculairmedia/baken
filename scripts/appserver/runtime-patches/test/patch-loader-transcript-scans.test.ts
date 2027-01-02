import { execFileSync } from "node:child_process";
import { test } from "node:test";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import { dirname, join } from "node:path";
import { tmpdir } from "node:os";
import { pathToFileURL } from "node:url";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

const bundle = process.env.TRANSCRIPT_BUNDLE ?? resolveDeployedLettaBundle();
const ENTRY = "await init_src5().then(() => exports_src2);";
const EXPORTS = "init_local_store(); init_local_backend(); export {LocalStore, LocalBackend, listConversationMessagePage, validateUnreadTranscriptHead, countLocalTranscriptMessagesOutsideContext, LOCAL_TRANSCRIPT_MESSAGE_FORMAT};";

test("measure unread head revalidation and unknown cursor", { skip: !bundle }, async (t) => {
  const dir = fs.mkdtempSync(join(tmpdir(), "lcp-transcript-"));
  const home = process.env.HOME;
  process.env.HOME = dir;
  t.after(() => { process.env.HOME = home; fs.rmSync(dir, { recursive: true, force: true }); });
  fs.symlinkSync(process.env.TRANSCRIPT_NODE_MODULES ?? join(dirname(bundle!), "node_modules"), join(dir, "node_modules"));
  const patched = patchLettaCodeSourceResultForTest(fs.readFileSync(bundle!, "utf8"));
  assert.ok(patched.appliedIds.includes("messagePaging"));
  const readBinding = patched.source.includes("function readJsonlFileSuffix(path34,") ? "readSync3" : "readSync4";
  const source = patched.source.replace(ENTRY, EXPORTS)
    .replace(`readSync as ${readBinding},`, "readSync as readSyncRaw,");
  assert.notEqual(source, patched.source);
  const modulePath = join(dir, "patched.mjs");
  fs.writeFileSync(modulePath, source + `
export let bytes = 0, reads = 0;
export function reset() { bytes = reads = 0; }
function ${readBinding}(...args) { const n = readSyncRaw(...args); bytes += n; reads++; return n; }
`);
  const mod = await import(pathToFileURL(modulePath).href);
  const agent_id = "agent-scan";
  const storageDir = join(dir, "backend");
  const seed = new mod.LocalStore(agent_id, { storageDir });
  const { id } = seed.createConversation({ agent_id });
  const folder = join(storageDir, "conversations", fs.readdirSync(join(storageDir, "conversations"))[0]);
  const path = join(folder, "messages.jsonl");
  const peak = process.env.TRANSCRIPT_LARGE ? 30_870 : 1_200;
  const fd = fs.openSync(path, "a");
  for (let i = 0; i < peak; i++) {
    const timestamp = 1_700_000_000_000 + i * 1000;
    const text = "x".repeat(i % 2000 === 51 ? 900_000 : 3800);
    fs.writeSync(fd, JSON.stringify({ type: "message", id: `entry-${i}`, parentId: i ? `entry-${i - 1}` : null,
      timestamp: new Date(timestamp).toISOString(), message: { id: `message-${i}`, role: "user", timestamp,
        content: [{ type: "text", text }] } }) + "\n");
  }
  fs.closeSync(fd);
  const fileBytes = fs.statSync(path).size;
  const measure = async (label: string, action: () => unknown) => {
    mod.reset();
    await new Promise<void>((resolve) => setImmediate(resolve));
    let last = performance.now(), longest = 0;
    const sample = () => { const now = performance.now(); longest = Math.max(longest, now - last); last = now; };
    const timer = setInterval(sample, 1);
    const result = await Promise.resolve().then(action).finally(() => { sample(); clearInterval(timer); });
    t.diagnostic(`${label}: ${mod.bytes}/${fileBytes} bytes, ${mod.reads} reads, ${longest.toFixed(1)} ms max tick gap`);
    return { result, bytes: mod.bytes };
  };
  await measure("A first", () => mod.validateUnreadTranscriptHead(path, fileBytes, storageDir, folder, []));
  const again = await measure("A repeat", () => mod.validateUnreadTranscriptHead(path, fileBytes, storageDir, folder, []));
  assert.ok(again.bytes <= 8192);
  const store = new mod.LocalStore(agent_id, { storageDir, seedDefaultAgent: false });
  const memory = join(dir, "memory");
  fs.mkdirSync(memory);
  const git = (...args: string[]) => execFileSync("git", ["-C", memory, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", ...args]);
  git("init", "-q");
  const commit = (text: string) => {
    fs.writeFileSync(join(memory, "notes.md"), text);
    git("add", "notes.md");
    git("commit", "-qm", text);
  };
  commit("before");
  const record = join(folder, "conversation.json");
  const saved = JSON.parse(fs.readFileSync(record, "utf8"));
  fs.writeFileSync(record, JSON.stringify({ ...saved, in_context_message_ids: [`message-${peak - 1}`] }));
  const promptBackend = Object.assign(Object.create(mod.LocalBackend.prototype), {
    store, isMemfsEnabledForAgent: () => true, memoryDirForAgent: () => memory, ensureLocalMemoryRepo: async () => {},
  });
  const turn = () => promptBackend.getOrCompileSystemPrompt(id, agent_id);
  const firstPrompt = await measure("turn cold", turn);
  assert.ok(firstPrompt.result.content.includes(`${peak - 1} previous messages`));
  assert.equal((await measure("turn before commit", turn)).bytes, 0);
  commit("after");
  const afterCommit = await measure("turn after commit", turn);
  assert.ok(afterCommit.result.midConversationSystemPrompt);
  assert.ok(afterCommit.bytes <= 4096);
  assert.equal((await measure("turn following", turn)).bytes, 0);
  fs.writeFileSync(record, JSON.stringify(saved));
  const backend = Object.create(mod.LocalBackend.prototype);
  backend.listConversationMessages = (id: string, query: object) => store.listConversationMessages(id, query);
  // Hydrator and recent-message reconciliation send a limited descending page.
  const reconnect = await measure("reconnect latest", () => mod.listConversationMessagePage(backend, id, { agent_id, order: "desc", limit: 50 }));
  assert.equal(reconnect.result.messages.length, 50);
  assert.ok(reconnect.bytes < fileBytes / 4);
  const unknown = await measure("B unknown", () => mod.listConversationMessagePage(backend, id, { agent_id, order: "desc", limit: 10, before: "absent" }));
  assert.ok(unknown.bytes >= fileBytes);
  const cached = await measure("B repeat", () => mod.listConversationMessagePage(backend, id, { agent_id, order: "desc", limit: 10, before: "absent" }));
  assert.deepEqual(cached.result, unknown.result);
  assert.ok(cached.bytes < fileBytes / 4);
  const extra = JSON.stringify({type: "message", id: "new-entry", parentId: `entry-${peak - 1}`,
    timestamp: "2024-01-01T00:00:00.000Z", message: { id: "new-message", role: "user", timestamp: 1704067200000,
      content: [{type: "text", text: "new"}] }}) + "\n";
  const count = (file: string, context = [`message-${peak - 1}`]) =>
    mod.countLocalTranscriptMessagesOutsideContext(file, mod.LOCAL_TRANSCRIPT_MESSAGE_FORMAT, context);
  const growing = join(dir, "growing.jsonl");
  fs.copyFileSync(path, growing);
  const growth = await measure("count concurrent append", async () => {
    const started = count(growing);
    await new Promise<void>(resolve => setImmediate(resolve));
    fs.appendFileSync(growing, extra);
    return started;
  });
  assert.equal(growth.result, peak - 1);
  assert.ok(growth.bytes < fileBytes * 1.15);
  const next = await measure("count after append", () => count(growing));
  assert.equal(next.result, peak);
  assert.ok(next.bytes < 9000);
  const replacing = join(dir, "replacing.jsonl");
  fs.copyFileSync(path, replacing);
  fs.writeFileSync(replacing + ".new", extra);
  const replacement = await measure("count concurrent replacement", async () => {
    const started = count(replacing);
    await new Promise<void>(resolve => setImmediate(resolve));
    fs.renameSync(replacing + ".new", replacing);
    return started;
  });
  assert.equal(replacement.result, 1);
  assert.ok(replacement.bytes < fileBytes * 1.15);
  const restless = join(dir, "restless.jsonl");
  fs.copyFileSync(path, restless);
  const settled = await count(restless);
  let done = false;
  const unsettled = count(restless).finally(() => { done = true; });
  for (let i = 1; !done; i++) {
    fs.utimesSync(restless, new Date(), new Date(Date.now() + i * 1000));
    await new Promise<void>(resolve => setImmediate(resolve));
  }
  assert.equal(await unsettled, settled, "a transcript that never rests keeps the last known count");
  const shared = join(dir, "shared.jsonl");
  fs.copyFileSync(path, shared);
  const concurrent = await measure("count two callers", () => Promise.all([count(shared), count(shared, ["absent"])]));
  assert.deepEqual(concurrent.result, [peak - 1, peak]);
  assert.ok(concurrent.bytes < fileBytes * 1.15);
  fs.appendFileSync(path, extra);
  const appended = await measure("A append", () => mod.validateUnreadTranscriptHead(path, fileBytes + Buffer.byteLength(extra), storageDir, folder, []));
  assert.ok(appended.bytes <= 8192 + Buffer.byteLength(extra));
  fs.truncateSync(path, fileBytes);
  const truncated = await measure("A truncate", () => mod.validateUnreadTranscriptHead(path, fileBytes, storageDir, folder, []));
  assert.ok(truncated.bytes >= fileBytes);
  fs.writeFileSync(path + ".replacement", '{"parts":[]}\n');
  fs.renameSync(path + ".replacement", path);
  assert.throws(() => mod.validateUnreadTranscriptHead(path, fs.statSync(path).size, storageDir, folder, []), /repair/i);
  t.diagnostic(`unknown cursor: ${unknown.result.messages.length} messages, hasMore=${unknown.result.hasMore}`);
});
