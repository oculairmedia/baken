import assert from "node:assert/strict";
import test from "node:test";
import { readFileSync } from "node:fs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

const MARK = "// lcp-agent-exchange-v1";
const STOCK_LOCAL_SEND =
  "      (deps.spawnLocal ?? spawnDetached)(launcher.command, launcher.args);\n" +
  "      return {\n" +
  "        content: JSON.stringify({\n" +
  '          status: "spawned",\n' +
  "          conversation_id: destination.conversationId\n" +
  "        }),\n";
const TURN_LOCK_RECEIPT =
  "      const lcpBusyTurn = globalThis.__lcpTurnLock.holder(backend3, destination.agentId, destination.conversationId); // lcp-conversation-turn-lock\n" +
  "      (deps.spawnLocal ?? spawnDetached)(launcher.command, launcher.args);\n" +
  "      return {\n" +
  "        content: JSON.stringify(lcpBusyTurn ? {\n" +
  '          status: "queued",\n' +
  "          conversation_id: destination.conversationId,\n" +
  '          delivery: "after_current_turn",\n' +
  "          note: \"The recipient had a turn in progress when you sent this. Your message waits and runs as one of the recipient's next turns, in order; don't resend it.\"\n" +
  "        } : {\n" +
  '          status: "spawned",\n' +
  "          conversation_id: destination.conversationId\n" +
  "        }),\n";

function bundleOrSkip(t: { skip: (reason: string) => void }): string | null {
  const path = resolveDeployedLettaBundle();
  if (!path) {
    t.skip("no deployed letta-code bundle on this host");
    return null;
  }
  return readFileSync(path, "utf8");
}

test("lcp-agent-exchange-v1: 0.34.70 local SendAgentMessage receipt exposes only safe correlation evidence", { timeout: 30_000 }, (t) => {
  const bundle = bundleOrSkip(t);
  if (!bundle) return;
  assert.equal(bundle.split(STOCK_LOCAL_SEND).length - 1, 1, "stock local send anchor is unique");

  const patched = patchLettaCodeSourceResultForTest(bundle);
  assert.equal(patched.skippedPatches, 0, "every deployed-runtime anchor applies, including turn-lock dependencies");
  assert.equal(patched.source.split(MARK).length - 1, 1, "exchange receipt is patched once");
  assert.equal(patched.source.split(TURN_LOCK_RECEIPT).length - 1, 0, "exchange patch consumes the turn-lock receipt exactly once");

  const from = patched.source.indexOf("async function send_agent_message(args, deps = {}) {");
  const to = patched.source.indexOf("    const receipt = await (deps.enqueue ?? enqueueConversationMessage)(", from);
  assert.ok(from >= 0 && to > from, "local branch remains in SendAgentMessage implementation");
  const localBranch = patched.source.slice(from, to);
  assert.match(localBranch, /status: lcpBusyTurn \? "queued" : "spawned"/);
  assert.match(localBranch, /client_message_id: clientMessageId/);
  assert.match(localBranch, /agent_id: destination\.agentId/);
  assert.match(localBranch, /conversation_id: destination\.conversationId/);
  assert.match(localBranch, /sender_agent_id: sender\.agentId/);
  assert.match(localBranch, /sender_conversation_id: sender\.conversationId/);
  assert.match(localBranch, /evidence: lcpBusyTurn \? "local_busy_receipt" : "local_child_started"/);
  assert.doesNotMatch(localBranch, /reasoning_message|system_prompt|transcript/);

  const drifted = patchLettaCodeSourceResultForTest(bundle.replace(STOCK_LOCAL_SEND, STOCK_LOCAL_SEND.replace('status: "spawned"', 'status: "different"')));
  assert.equal(drifted.source.includes(MARK), false, "a drifted upstream receipt cannot produce an exchange receipt");
  assert.equal(drifted.skippedPatches, patched.skippedPatches + 3, "turn-lock, its dependent model-settings patch, and exchange patch fail open together");
});

test("lcp-agent-exchange-v1: executable local branches preserve native status and expose scoped correlation fields", { timeout: 30_000 }, (t) => {
  const bundle = bundleOrSkip(t);
  if (!bundle) return;
  const source = patchLettaCodeSourceResultForTest(bundle).source;
  const from = source.indexOf("    if (!backend3.capabilities.environmentRouting) {\n      const launcher = resolveSubagentLauncher(");
  const to = source.indexOf("    const receipt = await (deps.enqueue ?? enqueueConversationMessage)(", from);
  assert.ok(from >= 0 && to > from);

  const spawned: string[][] = [];
  const argsStart = source.indexOf('function buildLocalSendArgs(');
  const argsEnd = source.indexOf('function spawnDetached(', argsStart);
  assert.ok(argsStart >= 0 && argsEnd > argsStart);
  const buildArgs = new Function(`${source.slice(argsStart, argsEnd)}\nreturn buildLocalSendArgs;`)();
  const previousTurnLock = (globalThis as { __lcpTurnLock?: unknown }).__lcpTurnLock;
  const run = new Function(
    "backend3", "destination", "deps", "resolveSubagentLauncher", "buildLocalSendArgs", "buildAgentSendReminder", "sender", "args", "clientMessageId",
    `${source.slice(from, to)}\nreturn null;`,
  );
  const receipt = (
    destination: { agentId: string; conversationId: string },
    clientMessageId: string,
    busy: boolean,
  ) => {
    (globalThis as { __lcpTurnLock?: unknown }).__lcpTurnLock = { holder: () => busy ? { pid: 123 } : null };
    return JSON.parse(run(
      { capabilities: { environmentRouting: false } },
      destination,
      { spawnLocal: (command: string, args: string[]) => spawned.push([command, ...args]) },
      (args: string[]) => ({ command: "letta", args }),
      buildArgs,
      () => "",
      { agentId: "agent-origin", conversationId: "conv-origin" },
      { message: "exact public message" },
      clientMessageId,
    ).content);
  };

  try {
    const taskA = receipt({ agentId: "agent-recipient", conversationId: "conv-task-a" }, "msg-a", false);
    const taskB = receipt({ agentId: "agent-recipient", conversationId: "conv-task-b" }, "msg-b", false);
    const queued = receipt({ agentId: "agent-recipient", conversationId: "conv-task-c" }, "msg-c", true);
    assert.deepEqual(taskA, {
      status: "spawned",
      client_message_id: "msg-a",
      agent_id: "agent-recipient",
      conversation_id: "conv-task-a",
      sender_agent_id: "agent-origin",
      sender_conversation_id: "conv-origin",
      evidence: "local_child_started",
    });
    assert.deepEqual(queued, {
      status: "queued",
      delivery: "after_current_turn",
      note: "The recipient had a turn in progress when you sent this. Your message waits and runs as one of the recipient's next turns, in order; don't resend it.",
      client_message_id: "msg-c",
      agent_id: "agent-recipient",
      conversation_id: "conv-task-c",
      sender_agent_id: "agent-origin",
      sender_conversation_id: "conv-origin",
      evidence: "local_busy_receipt",
    });
    assert.equal(taskB.conversation_id, "conv-task-b", "concurrent same-recipient tasks retain independently resolved destinations");
    assert.deepEqual(spawned, [
      ["letta", "--backend", "local", "-p", "--conv", "conv-task-a", "--client-message-id", "msg-a", "exact public message"],
      ["letta", "--backend", "local", "-p", "--conv", "conv-task-b", "--client-message-id", "msg-b", "exact public message"],
      ["letta", "--backend", "local", "-p", "--conv", "conv-task-c", "--client-message-id", "msg-c", "exact public message"],
    ]);
  } finally {
    if (previousTurnLock === undefined) delete (globalThis as { __lcpTurnLock?: unknown }).__lcpTurnLock;
    else (globalThis as { __lcpTurnLock?: unknown }).__lcpTurnLock = previousTurnLock;
  }
});
