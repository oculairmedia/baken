import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();
const ENV_ANCHOR = "    delete childEnv[SUBAGENT_CLOUD_OPTIONS_ENV];";

function patched(): string {
  assert.ok(path);
  return patchLettaCodeSourceResultForTest(readFileSync(path, "utf8")).source;
}

function slice(source: string, from: string, to: string): string {
  const start = source.indexOf(from);
  assert.ok(start >= 0, `missing ${from}`);
  const end = source.indexOf(to, start);
  assert.ok(end > start, `missing ${to}`);
  return source.slice(start, end);
}

/** The patch's helper functions, evaluated against stub letta-code dependencies. */
function helpers(stubs: Record<string, unknown>) {
  const body = slice(patched(), 'var SUBAGENT_MODEL_SETTINGS_ENV', "function takeSubagentCloudOptions() {");
  const names = Object.keys(stubs);
  return new Function(
    ...names,
    `${body}\nreturn { parseSubagentModelSettings, overlaySubagentModelSettings, applySubagentModelSettings, SUBAGENT_MODEL_SETTINGS_ENV };`,
  )(...names.map((n) => stubs[n]));
}

const getStringField = (obj: Record<string, unknown>, field: string) =>
  typeof obj[field] === "string" ? (obj[field] as string) : undefined;
const isRecord2 = (v: unknown) => typeof v === "object" && v !== null && !Array.isArray(v);

function recordingBackend() {
  const calls: { kind: string; id: string; body?: unknown; args?: unknown; options?: unknown }[] = [];
  const stored: Record<string, Record<string, unknown>> = {};
  const backend = {
    retrieveConversation: async (id: string) => ({ model: "openai/gpt-5.6-luna", agent_id: "agent-x", model_settings: stored[id] ?? {} }),
    retrieveAgent: async (id: string) => ({ model: "openai/gpt-5.6-luna", model_settings: stored[id] ?? {} }),
    updateConversation: async (id: string, body: any) => { calls.push({ kind: "conversation.patch", id, body }); stored[id] = body.model_settings; },
    updateAgent: async (id: string, body: any) => { calls.push({ kind: "agent.patch", id, body }); stored[id] = body.model_settings; },
  };
  const stubs = {
    getStringField,
    isRecord2,
    getBackend: () => backend,
    resolveAgentModelHandle: async () => "openai/gpt-5.6-luna",
    updateConversationLLMConfig: async (id: string, _h: string, args: any, options: any) => {
      calls.push({ kind: "conversation.update", id, args, options });
      stored[id] = { reasoning_effort: args.reasoning_effort, context_window_limit: args.context_window };
    },
    updateAgentLLMConfig: async (id: string, _h: string, args: any, options: any) => {
      calls.push({ kind: "agent.update", id, args, options });
      stored[id] = { reasoning_effort: args.reasoning_effort, context_window_limit: args.context_window };
    },
  };
  return { calls, stored, stubs };
}

test("frontmatter fields parse, and invalid values fail the definition loudly", () => {
  const { stubs } = recordingBackend();
  const h = helpers(stubs);
  assert.deepEqual(
    h.parseSubagentModelSettings({ contextWindow: "32000", maxOutputTokens: "900", reasoning: "low" }),
    { context_window: 32000, max_output_tokens: 900, reasoning_effort: "low" },
  );
  assert.equal(h.parseSubagentModelSettings({}), undefined);
  assert.deepEqual(h.parseSubagentModelSettings({ reasoning: "high" }), { reasoning_effort: "high" });
  assert.throws(() => h.parseSubagentModelSettings({ contextWindow: "lots" }), /contextWindow must be a positive integer/);
  assert.throws(() => h.parseSubagentModelSettings({ maxOutputTokens: "0" }), /maxOutputTokens must be a positive integer/);
  assert.throws(() => h.parseSubagentModelSettings({ reasoning: "max" }), /reasoning must be one of/);
});

test("an overlay keeps inherited settings unless it sets its own", () => {
  const { stubs } = recordingBackend();
  const h = helpers(stubs);
  const inherited = { modelSettings: { context_window: 64000 } };
  assert.deepEqual(h.overlaySubagentModelSettings({}, inherited), { context_window: 64000 });
  assert.deepEqual(h.overlaySubagentModelSettings({ reasoning: "low" }, inherited), { reasoning_effort: "low" });
});

test("a subagent in its own conversation gets every setting, and the output limit keeps reasoning", async () => {
  const { calls, stored, stubs } = recordingBackend();
  const h = helpers(stubs);
  process.env[h.SUBAGENT_MODEL_SETTINGS_ENV] = JSON.stringify({ context_window: 32000, max_output_tokens: 900, reasoning_effort: "low" });
  assert.equal(await h.applySubagentModelSettings("agent-x", "conv-1"), true);
  assert.equal(process.env[h.SUBAGENT_MODEL_SETTINGS_ENV], undefined, "the env var is consumed once");
  assert.deepEqual(calls.map((c) => c.kind), ["conversation.update", "conversation.patch"]);
  assert.deepEqual(calls[0].options, { contextWindowOverride: 32000 });
  assert.equal((stored["conv-1"] as any).max_tokens, 900);
  assert.equal((stored["conv-1"] as any).reasoning_effort, "low", "the output-limit write must not drop reasoning");
  assert.equal((stored["conv-1"] as any).context_window_limit, 32000);
});

test("a subagent running in its agent's default conversation is configured on that agent", async () => {
  const { calls, stored, stubs } = recordingBackend();
  const h = helpers(stubs);
  process.env[h.SUBAGENT_MODEL_SETTINGS_ENV] = JSON.stringify({ max_output_tokens: 900, reasoning_effort: "low" });
  assert.equal(await h.applySubagentModelSettings("agent-x", "default"), true);
  assert.deepEqual(calls.map((c) => c.kind), ["agent.update", "agent.patch"]);
  assert.ok(calls.every((c) => c.id === "agent-x"), "never a conversation literally named default");
  assert.equal((stored["agent-x"] as any).max_tokens, 900);
  assert.equal((stored["agent-x"] as any).reasoning_effort, "low");
});

test("no settings env means no update", async () => {
  const { calls, stubs } = recordingBackend();
  const h = helpers(stubs);
  delete process.env[h.SUBAGENT_MODEL_SETTINGS_ENV];
  assert.equal(await h.applySubagentModelSettings("agent-x", "conv-1"), false);
  assert.equal(calls.length, 0);
});

test("settings land after the turn lock and before the child's first turn", () => {
  const source = patched();
  const apply = source.indexOf("await applySubagentModelSettings(");
  assert.ok(apply > 0, "applied after the headless turn-lock acquire");
  const lock = source.lastIndexOf("__lcpTurnLock.acquireForHeadless(", apply);
  assert.ok(lock > 0 && apply - lock < 600, "applied immediately after the headless turn-lock acquire");
  const ready = source.lastIndexOf('markMilestone("HEADLESS_CONVERSATION_READY");', apply);
  const setConversation = source.indexOf("setConversationId(conversationId);", apply);
  assert.ok(ready > 0 && ready < lock, "inside the conversation-ready block");
  assert.ok(setConversation > apply, "before the child records its first conversation id");
});

test("the parent passes settings to the child and clears stale ones", () => {
  const source = patched();
  const start = source.indexOf(ENV_ANCHOR);
  assert.ok(start >= 0, `missing ${ENV_ANCHOR}`);
  const end = source.indexOf("wrapSubagentLauncher({", start);
  assert.ok(end > start, "the parent configures env before launching the sandbox");
  const block = source.slice(start, end);
  assert.ok(block.includes("delete childEnv[SUBAGENT_MODEL_SETTINGS_ENV];"));
  assert.match(
    block,
    /if \(config\d+\.modelSettings\)\n      childEnv\[SUBAGENT_MODEL_SETTINGS_ENV\] = JSON\.stringify\(config\d+\.modelSettings\)/,
  );
});

test("the patch applies once against the pinned bundle and is atomic on drift", () => {
  const raw = readFileSync(path!, "utf8");
  const result = patchLettaCodeSourceResultForTest(raw);
  assert.equal(result.skippedPatches, 0);
  assert.ok(result.source.includes("LETTA_SUBAGENT_MODEL_SETTINGS"));
  const drifted = patchLettaCodeSourceResultForTest(raw.replace(ENV_ANCHOR, ENV_ANCHOR.replace("childEnv", "childEnvironment")));
  assert.ok(drifted.skippedPatches >= 1);
  assert.ok(!drifted.source.includes("LETTA_SUBAGENT_MODEL_SETTINGS"), "no partial application");
});

test("maxOutputTokens on a profile/ model fails the definition instead of being dropped", () => {
  const { stubs } = recordingBackend();
  const h = helpers(stubs);
  assert.throws(
    () => h.parseSubagentModelSettings({ model: "profile/fast", maxOutputTokens: "900" }),
    /maxOutputTokens is not supported for profile\/ models/,
  );
  assert.deepEqual(h.parseSubagentModelSettings({ model: "profile/fast", contextWindow: "32000" }), { context_window: 32000 });
  assert.deepEqual(h.parseSubagentModelSettings({ model: "openai/gpt-5.6-luna", maxOutputTokens: "900" }), { max_output_tokens: 900 });
});
