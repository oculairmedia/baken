// Run: node --test scripts/appserver/runtime-patches/test/steering-consumption.test.mjs
// This is deliberately pinned to the 0.34.98 runtime fixture used by the steering investigation.
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";

// LETTA_STEERING_BUNDLE makes this usable against an installed test fixture; the
// default is the package location for the pinned 0.34.98 regression target.
const BUNDLE = process.env.LETTA_STEERING_BUNDLE ?? "/root/letta-code-0.34.98/node_modules/@letta-ai/letta-code/letta.js";
assert.ok(existsSync(BUNDLE), `missing pinned Letta bundle: ${BUNDLE}`);
const packageJson = join(dirname(BUNDLE), "package.json");
assert.ok(existsSync(packageJson), `bundle must be the letta-code package entry: ${BUNDLE}`);
assert.equal(JSON.parse(readFileSync(packageJson, "utf8")).version, "0.34.98", "test fixture must be pinned to Letta Code 0.34.98");
const source = readFileSync(BUNDLE, "utf8");

function between(start, end) {
  const from = source.indexOf(start);
  assert.notEqual(from, -1, `missing runtime anchor: ${start}`);
  const to = source.indexOf(end, from);
  assert.notEqual(to, -1, `missing runtime end anchor: ${end}`);
  return source.slice(from, to);
}

// Load the unmodified queue and ingress code from the pinned bundle. Stubbing only its
// external notification hook keeps this a real ordinary queue, rather than a lookalike.
const QueueRuntime = new Function(`${between("class QueueRuntime {", "var init_queue_runtime = __esm(() => {")}\nreturn QueueRuntime;`)();
const enqueueInboundUserMessage = new Function(
  "markLocalTurnScope",
  `${between("function enqueueInboundUserMessage(runtime, incoming, actingUserId, options = {}) {", "var init_inbound_queue = __esm(() => {")}\nreturn enqueueInboundUserMessage;`,
)(() => {});
const selectQueuedItems = new Function(
  "getStoredClientPreferences",
  "hasSameQueueScope",
  "normalizeClientPreferences",
  "hasImageContent",
  "getInboundImageFailureMode",
  `${between("function selectQueuedItems(runtime, options) {", "function consumeSelection(runtime, selection) {")}\nreturn selectQueuedItems;`,
)(
  () => ({}),
  (left, right) => (left.agentId ?? null) === (right.agentId ?? null) && (left.conversationId ?? null) === (right.conversationId ?? null),
  (preferences) => preferences,
  () => false,
  () => "reject",
);
const appendQueuedTurnToInput = new Function(
  "createTurnInputState",
  "mergeImageFailureModesByMessageOtid",
  "getInboundImageFailureModes",
  `${between("function appendQueuedTurnToInput(state2, queuedTurn) {", "var init_continuation_input = __esm(() => {")}\nreturn appendQueuedTurnToInput;`,
)(
  (messages, imageFailureModesByMessageOtid) => ({ ...imageFailureModesByMessageOtid ? { imageFailureModesByMessageOtid } : {}, messages }),
  () => undefined,
  () => undefined,
);

const approvalHandlerSource = between("async function handleApprovalStop(params) {", "var init_turn_approval = __esm(() => {");
function loadHandleApprovalStop(environment) {
  return new Function(...Object.keys(environment), `${approvalHandlerSource}\nreturn handleApprovalStop;`)(...Object.values(environment));
}

function runtime() {
  return {
    agentId: "agent",
    conversationId: "conversation",
    queueRuntime: new QueueRuntime(),
    queuedMessagesByItemId: new Map(),
    turnLifecycle: { kind: "running" },
  };
}

function acceptedInput(text, options = {}) {
  return {
    agentId: "agent",
    conversationId: "conversation",
    ...options,
    messages: [{ role: "user", content: [{ type: "text", text }], client_message_id: `client-${text}` }],
  };
}

function consumeOrdinarySelection(runtime) {
  const selected = selectQueuedItems(runtime);
  assert.ok(selected, "the ordinary continuation selects accepted user input");
  const batch = runtime.queueRuntime.consumeItems(selected.items.length);
  assert.ok(batch, "the native QueueRuntime consumes the selected items");
  const messages = batch.items.flatMap((item) => {
    const incoming = runtime.queuedMessagesByItemId.get(item.id);
    runtime.queuedMessagesByItemId.delete(item.id);
    return incoming.messages;
  });
  return { batch, messages };
}

// This mirrors the approval handler's explicit allowQueuedContinuation gate while
// retaining the bundle's native queue selection and continuation-input append.
function nextApprovalSenderPayload(runtime, allowQueuedContinuation = true) {
  const input = { messages: [{ type: "approval", approvals: [{ tool_call_id: "tool-3" }] }] };
  if (!allowQueuedContinuation) return input;
  const consumed = consumeOrdinarySelection(runtime);
  return appendQueuedTurnToInput(input, { messages: consumed.messages });
}

async function runActualApprovalStop(r, options = {}) {
  const sent = [];
  const noop = () => {};
  const handler = loadHandleApprovalStop({
    classifyApprovalsWithSuggestions: async () => ({ autoAllowed: [], autoDenied: [], needsUserInput: [] }), executeApprovalBatch: async () => [],
    ensureSecretsHydratedForAgent: async () => {}, sendApprovalContinuationWithRetry: async () => ({ kind: "stream", stream: {} }),
    waitForApprovalTransportOpen: async () => "open", createTurnCheckpoint: () => async () => {}, clearPendingApprovalBatchIds: noop, rememberPendingApprovalBatchIds: noop,
    createLifecycleMessageBase: () => ({}), emitCanonicalMessageDelta: noop,
    createApprovalDeliveryOwner: () => ({ isDeliveryReady: () => true, awaitTerminalDeliveries: async () => "open" }),
    checkpointToolExecution: async () => ({ beforeToolExecution: noop, afterToolExecution: noop, results: [], unstartedToolCallIds: [] }),
    createToolExecutionOutputEmitter: () => Object.assign(noop, { flush: noop }), isRemoteExternalTool: () => false,
    runWithRuntimeContext: async (_context, work) => work(), normalizeExecutionResultsForInterruptParity: (_r, _l, results) => results,
    validateApprovalResultIds: noop, emitToolExecutionStartedEvents: noop, emitToolExecutionFinishedEvents: () => [],
    emitInterruptToolReturnMessage: () => [], claimPendingTeleportAtBoundary: () => null, readInterruptedTurn: () => null,
    createTurnInputState: (messages) => ({ messages }), consumeQueuedTurn: (runtime) => {
      const consumed = consumeOrdinarySelection(runtime);
      return { dequeuedBatch: consumed.batch, queuedTurn: { messages: consumed.messages } };
    },
    appendQueuedTurnToInput, emitDequeuedUserMessage: noop, injectQueuedSkillContent: (messages) => messages,
    updateTurnInputMessagesPreservingOtids: (state, messages) => ({ ...state, messages }), setTurnLoopStatus: noop,
    debugLog: noop, mergeImageFailureModesByMessageOtid: () => undefined, gateTurnDispatch: () => undefined,
    debugLogApprovalResumeState: async () => {}, collectDecisionToolCallIds: () => [], collectApprovalResultToolCallIds: () => [],
    markAwaitingAcceptedApprovalContinuationRunId: noop, emitRuntimeStateUpdates: noop,
  });
  const lease = { signal: new AbortController().signal };
  Object.assign(r, {
    listener: {}, activeRunId: "run-3",
    turnLifecycle: { isCurrent: () => true, setExecutingToolCallIds: noop, markTransportInterruption: noop },
  });
  await handler({
    approvals: [{ toolCallId: "tool-3", toolName: "test", toolArgs: "{}" }], runtime: r, socket: {}, agentId: "agent", conversationId: "conversation",
    turnWorkingDirectory: "/tmp", turnPermissionModeState: { mode: "default" }, dequeuedBatchId: "initial", runId: "run-3", msgRunIds: ["run-3"],
    turnInput: { messages: [] }, turnLease: lease, buildSendOptions: () => ({}), allowQueuedContinuation: options.allowQueuedContinuation,
    dependencies: {
      classifyApprovals: async (approvals) => ({ autoAllowed: approvals.map((approval) => ({ approval })), autoDenied: [], needsUserInput: [] }),
      executeApprovalBatch: async () => { options.duringTool?.(); return [{ tool_call_id: "tool-3" }]; },
      ensureSecretsHydrated: async () => {},
      sendApprovalContinuation: async (_conversationId, messages) => { sent.push(messages); return { kind: "stream", stream: {} }; },
    },
  });
  assert.equal(sent.length, 1, "actual handleApprovalStop invokes its continuation sender once");
  return sent[0];
}

const prepareCommittedQueuedTurn = new Function(
  `${between("async function prepareCommittedQueuedTurn(runtime, options) {", "function computeListenerQueueBlockedReason(runtime) {")}\nreturn prepareCommittedQueuedTurn;`,
)();

test("0.34.98 committed queue preparation refuses a missing journal without consuming input", async () => {
  const r = runtime();
  r.listener = { acceptedInputDispositionLedger: {} };
  assert.equal(enqueueInboundUserMessage(r, acceptedInput("durable-steering"), null), true);
  await assert.rejects(prepareCommittedQueuedTurn(r), /Missing listener journal/);
  assert.equal(r.queueRuntime.readyLength, 1, "failed durable preparation preserves input");
});

// Evaluate the caller's actual gate rather than defaulting it to undefined.
const callerGate = source.match(/allowQueuedContinuation: (params\.parkedInput\.messages\.some\([^\n]+\)),/);
assert.ok(callerGate, "queued-turn caller gate exists");
const continuationParameters = new Function("params", `return { allowQueuedContinuation: ${callerGate[1]} };`);

test("0.34.98 caller-generated approval-only continuation preserves same-run steering", async () => {
  const r = runtime();
  const parameters = continuationParameters({ parkedInput: { messages: [{ type: "approval", approvals: [{ tool_call_id: "tool-3" }] }] } });
  const payload = await runActualApprovalStop(r, {
    ...parameters,
    duringTool: () => {
      assert.equal(enqueueInboundUserMessage(r, acceptedInput("caller-steering"), null), true);
    },
  });
  assert.equal(payload.filter((message) => message.client_message_id === "client-caller-steering").length, 1,
    "steering must reach the same-run sender before tool four");
  assert.equal(r.queueRuntime.readyLength, 0, "steering must not remain deferred");
});

test("0.34.98 ordinary tool continuation puts mid-tool input in the next model decision exactly once", async () => {
  const r = runtime();
  const events = [];
  const modelDecide = (input) => {
    events.push({ kind: "model", messages: input.messages });
    return events.filter((event) => event.kind === "model").length === 1 ? "tool-3" : "tool-4";
  };

  assert.equal(modelDecide({ messages: [{ role: "user", content: "begin" }] }), "tool-3");
  events.push({ kind: "tool-3-start" });
  const nextInput = await runActualApprovalStop(r, { duringTool: () => {
    assert.equal(enqueueInboundUserMessage(r, acceptedInput("steer-before-tool-4"), null), true);
    events.push({ kind: "input-accepted" });
    events.push({ kind: "tool-3-finished" });
  } });
  assert.equal(modelDecide({ messages: nextInput }), "tool-4", "the next decision, rather than a retry, chooses tool 4");

  const tool4Decision = events.at(-1);
  const steeringMessages = tool4Decision.messages.filter((message) => message.client_message_id === "client-steer-before-tool-4");
  assert.equal(steeringMessages.length, 1, "the accepted input reaches that decision exactly once");
  assert.equal(r.queueRuntime.readyLength, 0, "the native queue has no duplicate left for a later decision");
  assert.deepEqual(events.map((event) => event.kind), ["model", "tool-3-start", "input-accepted", "tool-3-finished", "model"]);
});

test("0.34.98 ordinary approval continuation includes noCoalesce input in its next sender payload", async () => {
  const r = runtime();
  assert.equal(enqueueInboundUserMessage(r, acceptedInput("separate-turn", { noCoalesce: true }), null), true);

  const senderPayload = await runActualApprovalStop(r);
  const inputMessages = senderPayload.filter((message) => message.client_message_id === "client-separate-turn");
  assert.equal(inputMessages.length, 1, "ordinary consumption has no continuation:true noCoalesce deferral");
});

test("0.34.98 allowQueuedContinuation=false excludes accepted input from the next sender payload", async () => {
  const r = runtime();
  assert.equal(enqueueInboundUserMessage(r, acceptedInput("do-not-append"), null), true);

  const senderPayload = await runActualApprovalStop(r, { allowQueuedContinuation: false });
  assert.equal(senderPayload.some((message) => message.client_message_id === "client-do-not-append"), false);
  assert.equal(r.queueRuntime.readyLength, 1, "the explicit gate leaves the accepted input for a later turn");
});

test("0.34.98 ordinary approval path consumes queued input after tool execution and before its model send", () => {
  const approvalStart = source.indexOf("async function handleApprovalStop(params) {");
  const approvalEnd = source.indexOf("async function handleIncomingMessageInner(", approvalStart);
  assert.ok(approvalStart >= 0 && approvalEnd > approvalStart, "approval handler anchors are present");
  const approval = source.slice(approvalStart, approvalEnd);
  const toolExecution = approval.indexOf("executionResults = await runWithRuntimeContext");
  const ordinaryConsume = approval.indexOf("consumeQueuedTurn(runtime)");
  const explicitGate = approval.indexOf("params.allowQueuedContinuation === false ? null");
  const append = approval.indexOf("nextTurnInput = appendQueuedTurnToInput");
  const modelSend = approval.indexOf("sendApprovalContinuation(conversationId");
  assert.ok(toolExecution >= 0 && toolExecution < explicitGate && explicitGate < ordinaryConsume, "the explicit opt-out precedes ordinary consumption");
  assert.ok(ordinaryConsume < append && append < modelSend, "ordinary consumption is appended before the next model send");

  const postStopRetry = approval.indexOf("async function sendPostStopRetry(params)");
  assert.ok(postStopRetry > modelSend, "post-stop retry is a later branch, not this ordinary-continuation proof");
});
