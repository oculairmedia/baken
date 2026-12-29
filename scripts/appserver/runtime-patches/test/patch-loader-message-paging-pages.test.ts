import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import { syncBuiltinESMExports } from "node:module";
import { dirname, join } from "node:path";
import { tmpdir } from "node:os";
import { pathToFileURL } from "node:url";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

const bundle = resolveDeployedLettaBundle();
const ENTRY = "await init_src5().then(() => exports_src2);";
const EXPORTS = "init_local_store(); init_local_backend(); export {LocalStore, LocalBackend, listConversationMessagePage};";

/** Loads the stock and the patched bundle as modules that expose the local store and the page function. */
async function loadBoth(dir: string) {
  const stock = fs.readFileSync(bundle!, "utf8");
  const patched = patchLettaCodeSourceResultForTest(stock);
  assert.ok(patched.appliedIds.includes("messagePaging"));
  assert.ok(stock.includes(ENTRY), "bundle entry point moved");
  fs.symlinkSync(join(dirname(bundle!), "node_modules"), join(dir, "node_modules"));
  const load = (name: string, source: string) => {
    const file = join(dir, name);
    fs.writeFileSync(file, source.replace(ENTRY, EXPORTS));
    return import(pathToFileURL(file).href);
  };
  return [await load("stock.mjs", stock), await load("patched.mjs", patched.source)];
}

/** Prompts, tool calls with results, a reply of several parts and some very long rows, in file order. */
function transcript(turns: number) {
  const rows: object[] = [{ type: "session", version: 3, id: "conversation", timestamp: new Date(1e12).toISOString() }];
  let parentId: string | null = null;
  let n = 0;
  const add = (role: string, content: object[], extra: object = {}) => {
    const id = `entry-${n}`;
    const timestamp = 1e12 + n * 1000;
    const message = { id: `message-${n}`, role, content, timestamp, ...extra };
    rows.push({ type: "message", id, parentId, timestamp: new Date(timestamp).toISOString(), message });
    parentId = id;
    n += 1;
  };
  for (let turn = 0; turn < turns; turn += 1) {
    add("user", [{ type: "text", text: `question ${turn}` }]);
    for (let step = 0; step < turn % 5; step += 1) {
      const call = `call-${turn}-${step}`;
      add("assistant", [{ type: "toolCall", id: call, name: "Bash", arguments: { command: "ls" } }], { stopReason: "toolUse" });
      const text = "é".repeat(turn % 9 === 4 ? 30_000 : 300);
      add("toolResult", [{ type: "text", text }], { toolCallId: call, toolName: "Bash", isError: false });
    }
    add("assistant", [{ type: "thinking", thinking: `thought ${turn}` }, { type: "text", text: `answer ${turn}` }], { stopReason: "stop" });
  }
  return rows.map((row) => `${JSON.stringify(row)}\n`).join("");
}

test("every page equals the stock result, with fewer store reads", { skip: !bundle }, async (t) => {
  const dir = fs.mkdtempSync(join(tmpdir(), "lcp-pages-"));
  const saved = process.env.HOME;
  process.env.HOME = dir;
  t.after(() => { process.env.HOME = saved; fs.rmSync(dir, { recursive: true, force: true }); });
  const modules = await loadBoth(dir);
  const storageDir = join(dir, "backend");
  const agent_id = "agent-paging";
  const seed = new modules[0].LocalStore(agent_id, { storageDir });
  const conversation = seed.createConversation({ agent_id });
  const folder = fs.readdirSync(join(storageDir, "conversations"))
    .map((name) => join(storageDir, "conversations", name))
    .find((path) => JSON.parse(fs.readFileSync(join(path, "conversation.json"), "utf8")).id === conversation.id)!;
  const file = join(folder, "messages.jsonl");
  fs.writeFileSync(file, transcript(160));

  const reads = [0, 0];
  const sides = modules.map((module, side) => {
    const store = new module.LocalStore(agent_id, { storageDir, seedDefaultAgent: false });
    const backend = Object.create(module.LocalBackend.prototype);
    backend.listConversationMessages = (id: string, query: object) => {
      reads[side] += 1;
      return store.listConversationMessages(id, query);
    };
    return (query: object) => module.listConversationMessagePage(backend, conversation.id, { agent_id, ...query });
  });
  const same = async (query: object) => {
    const [stock, patched] = [await sides[0](query), await sides[1](query)];
    assert.deepEqual(patched, stock, JSON.stringify(query));
    return stock;
  };
  const walk = async (limit: number) => {
    const seen: string[] = [];
    for (let before: string | undefined; ;) {
      const page = await same({ order: "desc", limit, before });
      seen.push(...page.messages.map((message: { id: string }) => message.id));
      if (!page.hasMore) return seen;
      assert.notEqual(page.nextBefore, before, "the cursor moves");
      before = page.nextBefore;
    }
  };

  const all = await walk(50);
  assert.ok(all.length > 400, `the walk saw ${all.length} messages`);
  assert.ok(reads[1] < reads[0], `patched ${reads[1]} store reads, stock ${reads[0]}`);
  for (const limit of [7, 49, 200, all.length, all.length + 1]) assert.deepEqual([...new Set(await walk(limit))], [...new Set(all)]);

  const middle = all[Math.floor(all.length / 2)];
  for (const query of [
    {}, { order: "desc" }, { order: "desc", limit: 1, before: middle }, { order: "desc", limit: 50, before: "unknown" },
    { order: "desc", limit: 5, after: middle }, { order: "asc", limit: 5 }, { order: "asc", limit: 5, after: middle },
    { order: "asc", limit: 5, before: middle },
  ]) await same(query);

  const grown = transcript(170);
  assert.ok(grown.startsWith(fs.readFileSync(file, "utf8")));
  fs.writeFileSync(file, grown);
  assert.ok((await walk(50)).length > all.length, "an append between pages is seen");
  fs.writeFileSync(file, transcript(20));
  assert.ok((await walk(50)).length < all.length, "a shortened file is read again");
});

test("completed active suffix matches stock pages without scanning archived rows", { skip: !bundle }, async (t) => {
  const dir = fs.mkdtempSync(join(tmpdir(), "lcp-active-pages-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const modules = await loadBoth(dir);
  const storageDir = join(dir, "backend");
  const agent_id = "agent-active";
  const seed = new modules[0].LocalStore(agent_id, { storageDir });
  const { id } = seed.createConversation({ agent_id });
  const folder = seed.conversationDirForKey(seed.conversationKey(id, agent_id));
  const file = join(folder, "messages.jsonl");
  const recordPath = join(folder, "conversation.json");
  const manifestPath = join(folder, "manifest.json");
  const record = JSON.parse(fs.readFileSync(recordPath, "utf8"));
  const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  const rows = Array.from({ length: 800 }, (_, i) => {
    const timestamp = 1e12 + i * 1000;
    return { type: "message", id: `entry-${i}`, parentId: i ? `entry-${i - 1}` : null,
      timestamp: new Date(timestamp).toISOString(), message: {
        id: `message-${i}`, role: "user", timestamp, content: [{ type: "text", text: `${i} ${"x".repeat(2048)}` }],
      } };
  });
  const jsonl = (items: object[]) => items.map(row => JSON.stringify(row) + "\n").join("");
  fs.writeFileSync(file, jsonl(rows));
  const { openSync, closeSync, readSync } = fs;
  const fds = new Set<number>();
  let bytes = 0;
  fs.openSync = ((path, ...args) => {
    const fd = openSync(path, ...args);
    if (path === file) fds.add(fd);
    return fd;
  }) as typeof openSync;
  fs.closeSync = fd => { fds.delete(fd); return closeSync(fd); };
  fs.readSync = ((fd, ...args) => {
    const n = Reflect.apply(readSync, fs, [fd, ...args]);
    if (fds.has(fd)) bytes += n;
    return n;
  }) as typeof readSync;
  syncBuiltinESMExports();
  t.after(() => { Object.assign(fs, { openSync, closeSync, readSync }); syncBuiltinESMExports(); });

  const same = async (query: object, short: boolean | "either") => {
    const results = [];
    for (const module of modules) {
      const store = new module.LocalStore(agent_id, { storageDir });
      const backend = Object.create(module.LocalBackend.prototype);
      backend.listConversationMessages = (id: string, query: object) => store.listConversationMessages(id, query);
      bytes = 0;
      const page = await module.listConversationMessagePage(backend, id, { agent_id, ...query });
      results.push({ page, bytes });
    }
    assert.deepEqual(results[1].page, results[0].page, JSON.stringify(query));
    const size = fs.statSync(file).size;
    if (short === true) {
      assert.ok(results[0].bytes >= size, "stock scans archived rows");
      assert.ok(results[1].bytes < size * 0.6, `patched read ${results[1].bytes} of ${size} bytes`);
    } else if (short === false) assert.ok(results[1].bytes >= size, "fallback still scans the whole file");
    return results[1].page;
  };
  const activate = (count: number, extras: string[] = []) => fs.writeFileSync(recordPath, JSON.stringify({
    ...record, in_context_message_ids: [...rows.slice(rows.length - count).map(row => row.message.id), ...extras],
  }));
  for (const count of [16, 49, 60, 200]) {
    activate(count);
    await same({ order: "desc", limit: count + 1 }, true);
    const exact = await same({ order: "desc", limit: count }, "either"); // Exact page need not scan in stock.
    assert.equal(exact.hasMore, false);
    for (const before of ["unknown", "message-799", "message-0"]) {
      await same({ order: "desc", limit: count, before }, true);
    }
    await same({ order: "asc", limit: 50 }, false);
  }
  activate(16, ["missing-active-id"]);
  await same({ order: "desc", limit: 50 }, false);
  activate(0);
  await same({ order: "desc", limit: 50, before: "unknown" }, false);
  activate(16);
  const last = rows.at(-1)!;
  fs.appendFileSync(file, jsonl([{ ...last, id: "duplicate-entry", parentId: last.id,
    message: { ...last.message, content: [{ type: "text", text: "latest duplicate" }] } }]));
  const updated = await same({ order: "desc", limit: 50 }, true);
  assert.match(JSON.stringify(updated.messages[0]), /latest duplicate/);
  fs.writeFileSync(file, jsonl(rows.map(row => row.message)));
  fs.writeFileSync(manifestPath, JSON.stringify({ ...manifest, schema_version: 1, message_format: "pi-ai-message-jsonl" }));
  await same({ order: "desc", limit: 50 }, false);
});
