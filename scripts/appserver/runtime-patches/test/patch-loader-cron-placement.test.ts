import { test } from "node:test";
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer, type Server } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { CRON_FENCE_SOURCE, bootSummary, patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

// runtime-host-v1 RH-3b: the patched scheduler asks the host's cron fence before it queues an
// occurrence and before the occurrence starts a turn. The fake fence below serves the answers of
// the contract fixture's `cron_fence` rows, which the Kotlin fence test reads too.

const bundle = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();
const contract = JSON.parse(readFileSync(new URL("../../../../docs/reference/contracts/node/runtime-host-v1.json", import.meta.url), "utf8"));
type Answer = { decision: string; reason?: string };
type Request = { op: string; token: string; session: string; action: string; agent_id: string; occurrence_ids: string[] };

/** The fence exactly as the patch injects it into letta.js. */
const cronFenceFactory = new Function(`return (${CRON_FENCE_SOURCE})`)() as (env: Record<string, string>, builtins: (id: string) => unknown) => {
  ask(action: string, agentId: string, ids: string[]): Promise<Answer>;
  settle(ids: string[]): Promise<void>;
  release(ids: string[]): void;
};

/** A host fence on loopback announced in a temporary backend, answering with [answer]. */
async function fakeFence(answer: (request: Request) => Answer | null) {
  const backend = mkdtempSync(join(tmpdir(), "lcp-cron-fence-"));
  const token = randomUUID();
  const requests: Request[] = [];
  let dropSettles = false;
  const server: Server = createServer((socket) => {
    let buffer = "";
    socket.setEncoding("utf8");
    socket.on("data", (chunk) => {
      buffer += chunk;
      const newline = buffer.indexOf("\n");
      if (newline < 0) return;
      const request = JSON.parse(buffer.slice(0, newline)) as Request;
      requests.push(request);
      const reply = hostReply(request, buffer);
      // A null reply is a host that took the request but never answered it (a lost reply).
      if (reply === null) socket.destroy();
      else socket.end(JSON.stringify(reply) + "\n");
    });
  });
  // RH-3b.2: a wrong token or an oversized request is denied; a settle is acknowledged unless dropped.
  function hostReply(request: Request, line: string): Answer | null {
    const oversized = request.occurrence_ids.length > 256 || Buffer.byteLength(line) > 64 * 1024;
    if (request.token !== token || oversized) return { decision: "denied" };
    if (request.action !== "settle") return answer(request);
    return dropSettles ? null : { decision: "ok" };
  }
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = (server.address() as { port: number }).port;
  const announce = (pid = process.pid) =>
    writeFileSync(join(backend, ".baken-cron-fence.json"), JSON.stringify({ v: 1, port, token, pid }), { mode: 0o600 });
  announce();
  const fence = cronFenceFactory({ LETTA_LOCAL_BACKEND_DIR: backend }, (id: string) => process.getBuiltinModule(id));
  return {
    backend, requests, fence, announce,
    dropSettles(value: boolean) { dropSettles = value; },
    async close() {
      await new Promise<void>((resolve) => server.close(() => resolve()));
      rmSync(backend, { recursive: true, force: true });
    },
  };
}

const settled = (requests: Request[]) => requests.filter((r) => r.action === "settle").flatMap((r) => r.occurrence_ids);

// Patching the whole bundle takes seconds: do it once for the file.
let patchedResult: ReturnType<typeof patchLettaCodeSourceResultForTest> | undefined;
function patched() {
  assert.ok(bundle, "the pinned letta-code bundle is required");
  patchedResult ??= patchLettaCodeSourceResultForTest(readFileSync(bundle, "utf8"));
  return patchedResult;
}

/** The patched bundle's createCronFire, over an in-memory cron store. */
function patchedCronFire() {
  const source = patched().source;
  const start = source.indexOf("function cronOccurrenceId(taskId, intended, trigger) {");
  const end = source.indexOf("var init_cron_fire = __esm(");
  assert.ok(start >= 0 && end > start, "createCronFire slice");
  const make = new Function("randomUUID71", "cronMatchesTime", "editCronStore", "projectTaskQueued",
    `${source.slice(start, end)}\nreturn { createCronFire, cronOccurrenceId };`);
  return make(randomUUID, () => true, null, (task: Record<string, unknown>) => {
    task.last_run_outcome = "queued";
  }) as {
    createCronFire: (options: Record<string, unknown>) => CronFire;
    cronOccurrenceId: (taskId: string, intended: Date, trigger: string) => string;
  };
}

interface CronFire {
  submit(rows: Row[], replay?: boolean): Promise<Set<string>>;
  release(ids: string[]): void;
  afterDispatch(ids: string[]): () => void;
  started(ids: string[], turn: unknown): Promise<void>;
}
interface Row { id: string; taskId: string; agentId: string; conversationId: string; text: string; at: string; trigger: string }

/** A scheduler over one recurring task of agent-alpha, with what it queued, skipped and started. */
function scheduler(fence: unknown) {
  const { createCronFire, cronOccurrenceId } = patchedCronFire();
  const task = { id: "task1", agent_id: "agent-alpha", status: "active", recurring: true, cron: "* * * * *", last_occurrence_id: null };
  const store = { data: { tasks: [task] } };
  const queued: string[] = [];
  const skipped: Array<[string, string]> = [];
  const refusedStarts: Array<[string[], string]> = [];
  const startedLog: string[][] = [];
  const fire = createCronFire({
    fence,
    transaction: async (edit: (draft: unknown, publish: () => Promise<void>) => Promise<void>) =>
      edit({ data: store.data, changed: false }, async () => {}),
    log: {
      async claim(rows: Row[]) { return rows.map((row) => row.id); },
      async claimed() { return []; },
      async drop() {},
      async started(ids: string[]) { startedLog.push(ids); },
    },
    accepts: () => true,
    enqueue(row: Row) { queued.push(row.id); return true; },
    projected() {},
    async skipped() {},
    fenceSkipped: async (row: Row, reason: string) => { skipped.push([row.id, reason]); },
    fenceRefusedStart: async (ids: string[], reason: string) => { refusedStarts.push([ids, reason]); },
  });
  const row = (minute: number): Row => {
    const at = new Date(Date.UTC(2026, 11, 18, 4, minute));
    return { id: cronOccurrenceId(task.id, at, "automatic"), taskId: task.id, agentId: task.agent_id, conversationId: "default", text: "tick", at: at.toISOString(), trigger: "automatic" };
  };
  let current = true;
  const turn = { runtime: { agentId: "agent-alpha", turnLifecycle: { isCurrent: () => current } }, lease: { signal: { aborted: false } } };
  return { fire, row, queued, skipped, refusedStarts, startedLog, turn, endTurn: () => { current = false; } };
}

test("fixture: the scheduler queues only an admitted occurrence and records a skip with its reason", async () => {
  for (const fixture of contract.cron_fence) {
    const f = await fakeFence(() => fixture.answer);
    try {
      const s = scheduler(f.fence);
      const row = s.row(1);
      const accepted = await s.fire.submit([row]);
      if (fixture.answer.decision === "admit") {
        assert.deepEqual([...accepted], [row.id], fixture.name);
        assert.deepEqual(s.queued, [row.id], fixture.name);
      } else {
        assert.equal(accepted.size, 0, fixture.name);
        assert.deepEqual(s.queued, [], fixture.name);
        assert.deepEqual(s.skipped, [[row.id, fixture.answer.reason]], fixture.name);
      }
      assert.deepEqual(f.requests[0].occurrence_ids, [row.id]);
      assert.equal(f.requests[0].action, "admit");
      assert.equal(f.requests[0].agent_id, "agent-alpha");
    } finally {
      await f.close();
    }
  }
});

test("a move between two scheduled fires neither double-fires nor fires during the move", async () => {
  let placement: Answer = { decision: "admit" };
  const f = await fakeFence(() => placement);
  try {
    const s = scheduler(f.fence);
    const first = s.row(1);
    assert.deepEqual([...await s.fire.submit([first])], [first.id]);
    await s.fire.started([first.id], s.turn);
    assert.deepEqual(s.startedLog, [[first.id]]);

    // The move starts: the source's fence is closed. The next fire is skipped, never queued.
    placement = { decision: "skip", reason: "moving" };
    const second = s.row(2);
    assert.equal((await s.fire.submit([second])).size, 0);
    // The move committed: this node no longer holds the agent.
    placement = { decision: "skip", reason: "not_holder" };
    const third = s.row(3);
    assert.equal((await s.fire.submit([third])).size, 0);

    assert.deepEqual(s.queued, [first.id], "only the fire before the move ran here");
    assert.deepEqual(s.skipped, [[second.id, "moving"], [third.id, "not_holder"]]);
    assert.deepEqual(s.startedLog, [[first.id]]);
  } finally {
    await f.close();
  }
});

test("an occurrence queued before the fence closed does not start its turn", async () => {
  let placement: Answer = { decision: "admit" };
  const f = await fakeFence(() => placement);
  try {
    const s = scheduler(f.fence);
    const row = s.row(1);
    await s.fire.submit([row]);
    placement = { decision: "skip", reason: "moving" };
    await assert.rejects(s.fire.started([row.id], s.turn), /skipped: moving/);
    assert.deepEqual(s.startedLog, [], "no turn started");
    assert.deepEqual(s.refusedStarts, [[[row.id], "moving"]]);
    // RH-3b.3: the refused start itself ends the occurrence on the fence; nothing is left to settle.
    await new Promise((resolve) => setTimeout(resolve, 100));
    assert.deepEqual(f.requests.map((r) => r.action), ["admit", "start"]);
  } finally {
    await f.close();
  }
});

test("a started occurrence is settled when its turn ends, which is the scheduler's acknowledgement", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    const s = scheduler(f.fence);
    const row = s.row(1);
    await s.fire.submit([row]);
    await s.fire.started([row.id], s.turn);
    await new Promise((resolve) => setTimeout(resolve, 400));
    assert.deepEqual(settled(f.requests), [], "busy while the turn runs");
    s.endTurn();
    await new Promise((resolve) => setTimeout(resolve, 400));
    assert.deepEqual(settled(f.requests), [row.id]);
  } finally {
    await f.close();
  }
});

test("a released or dispatched occurrence settles once", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    const s = scheduler(f.fence);
    const [a, b] = [s.row(1), s.row(2)];
    await s.fire.submit([a]);
    await s.fire.submit([b]);
    s.fire.release([a.id]);
    s.fire.afterDispatch([b.id])();
    s.fire.release([a.id]);
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.deepEqual(settled(f.requests).sort(), [a.id, b.id].sort());
  } finally {
    await f.close();
  }
});

test("no announcement or a dead host admits everything; a broken one fails closed", async () => {
  const f = await fakeFence(() => ({ decision: "skip", reason: "not_holder" }));
  try {
    f.announce(2 ** 22 + 12345);
    assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@1"]), { decision: "admit" }, "dead pid: ungoverned");
    rmSync(join(f.backend, ".baken-cron-fence.json"));
    assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@2"]), { decision: "admit" }, "no file: ungoverned");
    writeFileSync(join(f.backend, ".baken-cron-fence.json"), "{not json");
    assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@3"]),
      { decision: "skip", reason: "placement_unavailable" });
    assert.equal(f.requests.length, 0);
  } finally {
    await f.close();
  }
});

const managed = JSON.parse(readFileSync(new URL("../../../../docs/reference/contracts/node/runtime-host-v2.json", import.meta.url), "utf8")).scheduler;

function managedFence(backend: string, session: string) {
  return cronFenceFactory({ LETTA_LOCAL_BACKEND_DIR: backend, [managed.variable]: session },
    (id: string) => process.getBuiltinModule(id));
}

test("managed scheduler skips missing or dead fences even for a queued start", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  const unavailable = { decision: "skip", reason: "placement_unavailable" };
  try {
    const child = managedFence(f.backend, managed.current);
    assert.deepEqual(await child.ask("admit", "agent-alpha", ["t@1"]), { decision: "admit" });
    f.announce(2 ** 22 + 12345);
    assert.deepEqual(await child.ask("start", "agent-alpha", ["t@1"]), unavailable);
    rmSync(join(f.backend, ".baken-cron-fence.json"));
    assert.deepEqual(await child.ask("admit", "agent-alpha", ["t@2"]), unavailable);
    assert.deepEqual(await managedFence("", managed.current).ask("start", "agent-alpha", ["t@3"]), unavailable);
  } finally {
    await f.close();
  }
});

test("managed scheduler pins its host-issued session and rejects malformed input", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    const child = managedFence(f.backend, managed.current);
    await child.ask("admit", "agent-alpha", ["t@1"]);
    await child.ask("start", "agent-alpha", ["t@1"]);
    await child.settle(["t@1"]);
    assert.deepEqual(f.requests.map(r => r.session), Array(3).fill(managed.current));
    for (const invalid of managed.invalid) {
      assert.deepEqual(await managedFence(f.backend, invalid).ask("admit", "agent-alpha", ["t@2"]),
        { decision: "skip", reason: "placement_unavailable" });
    }
    assert.equal(f.requests.length, 3);
  } finally {
    await f.close();
  }
});

test("pinned anchors apply once, drift is atomic, and the bundle still parses", () => {
  assert.ok(bundle);
  const raw = readFileSync(bundle, "utf8");
  const result = patched();
  const expected = raw.includes("  loadAgentRecord(agentId) {") ? 48 : 49;
  assert.equal(result.appliedPatches, expected);
  assert.equal(result.skippedPatches, 0);
  assert.ok(result.appliedIds.includes("cronPlacement"));
  assert.match(bootSummary(result), new RegExp(`^lcp-patches applied=${expected} skipped=0 `));
  assert.equal(result.source.split("globalThis.__lcpCronFence ??=").length, 2, "helper injected once");
  assert.equal(patchLettaCodeSourceResultForTest(result.source).source.split("globalThis.__lcpCronFence ??=").length, 2,
    "a second pass is a no-op");

  const drifted = raw.replace("    cancel(ids) {\n      return settle3(", "    cancel(ids) {\n      return  settle3(");
  assert.notEqual(drifted, raw);
  const drift = patchLettaCodeSourceResultForTest(drifted);
  assert.equal(drift.appliedPatches, expected - 1);
  assert.equal(drift.skippedPatches, 1);
  assert.ok(!drift.source.includes("__lcpCronFence"), "no partial patch");
});

test("a lost settle reply keeps the occurrence pending and the next settle retries it", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    const s = scheduler(f.fence);
    const [a, b] = [s.row(1), s.row(2)];
    await s.fire.submit([a]);
    await s.fire.submit([b]);
    f.dropSettles(true);
    s.fire.release([a.id]);
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.deepEqual(settled(f.requests), [a.id], "the settle was sent once and its reply lost");
    f.dropSettles(false);
    s.fire.release([b.id]);
    await new Promise((resolve) => setTimeout(resolve, 200));
    const acked = f.requests.filter((r) => r.action === "settle").slice(1).flatMap((r) => r.occurrence_ids);
    assert.deepEqual(acked.sort(), [a.id, b.id].sort(), "the unacknowledged occurrence is settled again");
  } finally {
    await f.close();
  }
});

test("an admit whose answer is lost is skipped and compensated with a settle", async () => {
  const f = await fakeFence(() => null);
  try {
    const s = scheduler(f.fence);
    const row = s.row(1);
    assert.equal((await s.fire.submit([row])).size, 0);
    assert.deepEqual(s.skipped, [[row.id, "placement_unavailable"]], "still skipped, never queued");
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.deepEqual(settled(f.requests), [row.id], "the host may have registered it, so it is settled");
  } finally {
    await f.close();
  }
});

test("settles above the host's 256-id limit are sent in acceptable batches", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    const ids = Array.from({ length: 300 }, (_, i) => `task@${i}`);
    for (const id of ids) await f.fence.ask("admit", "agent-alpha", [id]);
    await f.fence.settle(ids);
    const batches = f.requests.filter((r) => r.action === "settle");
    assert.ok(batches.every((r) => r.occurrence_ids.length <= 256), "no batch over the host's limit");
    assert.deepEqual(batches.flatMap((r) => r.occurrence_ids).sort(), [...ids].sort(), "every occurrence settled once");
  } finally {
    await f.close();
  }
});

test("an announcement that parses to a non-object fails closed", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    for (const text of ["null", "42", "[]", "\"x\""]) {
      writeFileSync(join(f.backend, ".baken-cron-fence.json"), text);
      assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@1"]),
        { decision: "skip", reason: "placement_unavailable" }, text);
    }
  } finally {
    await f.close();
  }
});

test("known admission stays pending settlement when announcement becomes unreadable before start", async () => {
  const f = await fakeFence(() => ({ decision: "admit" }));
  try {
    assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@1"]), { decision: "admit" });
    writeFileSync(join(f.backend, ".baken-cron-fence.json"), "{broken");
    assert.deepEqual(await f.fence.ask("start", "agent-alpha", ["t@1"]),
      { decision: "skip", reason: "placement_unavailable" });
    // First-time admission while unreadable should not be queued for settlement.
    assert.deepEqual(await f.fence.ask("admit", "agent-alpha", ["t@unseen"]),
      { decision: "skip", reason: "placement_unavailable" });
    f.announce();
    await f.fence.settle([]);
    assert.deepEqual(settled(f.requests), ["t@1"], "only the previously admitted occurrence is settled");
  } finally {
    await f.close();
  }
});

test("replay filter failure releases rows already admitted in the same batch", async () => {
  let calls = 0;
  const f = await fakeFence(() => (++calls === 1 ? { decision: "admit" } : { decision: "skip", reason: "not_holder" }));
  try {
    const { createCronFire, cronOccurrenceId } = patchedCronFire();
    const fire = createCronFire({
      fence: f.fence,
      transaction: async (edit: (draft: unknown, publish: () => Promise<void>) => Promise<void>) =>
        edit({ data: { tasks: [] }, changed: false }, async () => {}),
      log: {
        async claim(rows: Row[]) { return rows.map((r) => r.id); },
        async claimed() { return []; },
        async drop() { throw new Error("journal drop failed"); },
        async started() {},
      },
      accepts: () => true,
      enqueue: () => true,
      projected() {},
      async skipped() {},
      fenceSkipped: async () => {},
    });
    const at1 = new Date(Date.UTC(2026, 11, 18, 4, 1));
    const at2 = new Date(Date.UTC(2026, 11, 18, 4, 2));
    const a: Row = { id: cronOccurrenceId("task1", at1, "automatic"), taskId: "task1", agentId: "agent-alpha", conversationId: "default", text: "a", at: at1.toISOString(), trigger: "automatic" };
    const b: Row = { id: cronOccurrenceId("task1", at2, "automatic"), taskId: "task1", agentId: "agent-alpha", conversationId: "default", text: "b", at: at2.toISOString(), trigger: "automatic" };
    await assert.rejects(fire.submit([a, b], true), /journal drop failed/);
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.deepEqual(settled(f.requests), [a.id], "admitted row A was released when dropping B failed");
  } finally {
    await f.close();
  }
});

test("a refused automatic one-shot logs outcome skipped and skips marking a rescheduled task missed", async () => {
  const source = patched().source;
  const start = source.indexOf("async function __lcpCronSkip(");
  const end = source.indexOf("async function handleMissedOneShot(");
  assert.ok(start >= 0 && end > start, "__lcpCronSkip slice");
  const logs: Array<Record<string, unknown>> = [];
  const task: Record<string, unknown> = {
    id: "task-one", agent_id: "agent-alpha", conversation_id: "default",
    recurring: false, status: "active", scheduled_for: "2026-12-18T05:00:00.000Z", missed_count: 0,
  };
  const make = new Function("getTask", "updateTask", "appendCronRunLog", "getCronRunLogPath", "debugWarn",
    `${source.slice(start, end)}\nreturn __lcpCronSkip;`);
  let rescheduleBeforeUpdate = false;
  const skip = make(
    async () => ({ ...task }),
    async (_id: string, mutate: (t: Record<string, unknown>) => void, pred: (t: Record<string, unknown>) => boolean) => {
      if (rescheduleBeforeUpdate) task.scheduled_for = "2026-12-18T06:00:00.000Z";
      if (!pred(task)) return null;
      mutate(task);
      return task;
    },
    async (_path: string, entry: Record<string, unknown>) => { logs.push(entry); },
    () => "/tmp/log",
    () => {},
  ) as (taskId: string, row: Record<string, unknown>, reason: string) => Promise<void>;

  // Rescheduled between read and update: must not mark the new schedule missed.
  rescheduleBeforeUpdate = true;
  await skip("task-one", { id: "task-one@2026-12-18T05:00:00.000Z", at: "2026-12-18T05:00:00.000Z", trigger: "automatic" }, "not_holder");
  assert.equal(task.status, "active", "rescheduled one-shot stays active");
  assert.equal(logs[0].status, "skipped");
  assert.equal(logs[0].outcome, "skipped");

  // Unchanged schedule: task ends missed, run log records skipped per RH-3b.5.
  rescheduleBeforeUpdate = false;
  await skip("task-one", { id: "task-one@2026-12-18T06:00:00.000Z", at: "2026-12-18T06:00:00.000Z", trigger: "automatic" }, "not_holder");
  assert.equal(task.status, "missed", "unchanged one-shot is marked missed");
  assert.equal(task.last_run_outcome, "missed");
  assert.equal(logs[1].status, "skipped");
  assert.equal(logs[1].outcome, "skipped");
});
