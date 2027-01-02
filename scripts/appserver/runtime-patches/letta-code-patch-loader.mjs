// Node.js ESM loader hook that applies runtime patches to letta-code's bundled CLI.
// Fixes settle-on-turn agent-id bug, thinking settings schema violations, and model_settings inheritance edge cases.
/**
 * lcp-ith — runtime patch for letta-code's `executeConversationTurn`
 * settle-on-turn bug.
 *
 * Upstream bug (letta-code 0.26.1, letta.js around line 196391):
 *
 *   if (!isApprovalTurn) {
 *     this.store.settleInterruptedToolCalls(conversationId, {
 *       reason: TURN_DID_NOT_COMPLETE
 *     });
 *   }
 *
 * The call omits `agentId`. Inside the store, `toolSettlementTargets`
 * with no agent id calls `findConversation(conversationId)` with no
 * agent id either; that lookup builds the cache key as
 *   "default":"<defaultAgentId>"  i.e.  "default:agent-local-default"
 * and misses for any migrated agent whose id is `agent-<uuid>`. Settle
 * silently returns 0; any orphaned tool_use on disk (worker SIGTERM
 * mid-turn, context-exceeded mid-tool-result, etc.) is never closed
 * out. Every subsequent turn against the affected conversation fails
 * Anthropic validation with
 *   "tool_use ids were found without tool_result blocks immediately
 *    after: toolu_XXX..."
 *
 * The patched call passes `body.agent_id` (the authoritative agent id
 * the SDK puts in the request body — same value `appendTurnInput`
 * derives) with a graceful fallback to the store's
 * `resolveAgentIdForConversation` helper for any older call shape that
 * doesn't carry it. With the right agent id, `toolSettlementTargets`
 * hits the conversation cache, `settleInterruptedToolCallsForConversation`
 * synthesizes an error tool_result for every orphan tool_use, and the
 * next API request goes out with a matched tool_use/tool_result pair.
 *
 * Fail-safe: if a future letta-code release changes the literal source
 * text we're matching, this loader logs a warning and returns the
 * original module unchanged. Better unpatched than refusing to start.
 */
import { createHash } from "node:crypto";
import { readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { resolve as resolvePath } from "node:path";

const TARGET_PATH = process.env["LETTA_CLI_PATH_REAL"] ?? "";

// Where the loader also writes its boot summary line, so a node that does not supervise this
// process (a separate service unit) can read the applied patch set. Unset: no file is written.
const STATUS_FILE = process.env["LETTA_PATCH_STATUS_FILE"] ?? "";

// lcp-path-parity: children inherit this loader through NODE_OPTIONS but resolve `letta` from
// PATH, so a PATH entry that is a different @letta-ai/letta-code install (a self-updated global)
// loaded as a bundle that is not the pin, ran UNPATCHED with no boot summary at all. Such a load
// is now reported loudly; with LETTA_PATCH_STRICT_PATH=1 the loader refuses to load it at all.
const STRICT_PATH = process.env["LETTA_PATCH_STRICT_PATH"] === "1";
const reportedBundleMismatches = new Set();

// lcp-reflection-controls: Letta's persisted reflection settings are copied
// field-by-field, so new per-agent keys need every read/write/command site to
// land together. The launch wrapper leaves the stock launch body intact: this
// matters because every automatic and manual caller is function-hoisted to the
// wrapper, while the stock onComplete callback keeps its own lifecycle.
const REFLECTION_CONTROLS_HELPER = `
globalThis.__lcpReflectionOutcomes = globalThis.__lcpReflectionOutcomes || new Map();
globalThis.__lcpRecordReflectionOutcome = function(agentId, outcome) {
  if (typeof agentId !== "string" || !agentId) return;
  globalThis.__lcpReflectionOutcomes.set(agentId, { ...outcome, at: new Date().toISOString() });
};
globalThis.__lcpReflectionLastOutcome = function(agentId) {
  return globalThis.__lcpReflectionOutcomes.get(agentId) ?? null;
};
`;

const REFLECTION_CONTROLS_PATCHES_0_34_39 = [
  {
    token: `function applyPersistedAgentScopedSettings(base2, raw2) {\n  if (!raw2) {\n    return base2;\n  }\n  return {\n    trigger: normalizeTrigger(raw2.trigger, base2.trigger),\n    stepCount: normalizeStepCount(raw2.stepCount, base2.stepCount),\n    merge: normalizeMerge(raw2.merge, base2.merge),\n    mergeInstructions: normalizeMergeInstructions(raw2.mergeInstructions, base2.mergeInstructions)\n  };\n}\nfunction legacyModeToReflectionSettings`,
    replacement: `function applyPersistedAgentScopedSettings(base2, raw2) {\n  if (!raw2) {\n    return base2;\n  }\n  return {\n    trigger: normalizeTrigger(raw2.trigger, base2.trigger),\n    stepCount: normalizeStepCount(raw2.stepCount, base2.stepCount),\n    merge: normalizeMerge(raw2.merge, base2.merge),\n    mergeInstructions: normalizeMergeInstructions(raw2.mergeInstructions, base2.mergeInstructions),\n    model: raw2.model === null || typeof raw2.model === "string" ? raw2.model : base2.model ?? null,\n    focusInstructions: typeof raw2.focusInstructions === "string" ? raw2.focusInstructions : base2.focusInstructions ?? ""\n  };\n}\nfunction legacyModeToReflectionSettings`,
  },
  {
    token: `  const merge4 = normalizeMerge(settings3.merge, DEFAULT_REFLECTION_SETTINGS.merge);\n  const mergeInstructions = normalizeMergeInstructions(settings3.mergeInstructions, DEFAULT_REFLECTION_SETTINGS.mergeInstructions);\n  const legacyMode = reflectionSettingsToLegacyMode(settings3);`,
    replacement: `  const merge4 = normalizeMerge(settings3.merge, DEFAULT_REFLECTION_SETTINGS.merge);\n  const mergeInstructions = normalizeMergeInstructions(settings3.mergeInstructions, DEFAULT_REFLECTION_SETTINGS.mergeInstructions);\n  const currentSettings = getReflectionSettings(agentId, workingDirectory);\n  const model = settings3.model === undefined ? currentSettings.model ?? null : settings3.model === null ? null : typeof settings3.model === "string" ? settings3.model : null;\n  const focusInstructions = settings3.focusInstructions === undefined ? currentSettings.focusInstructions ?? "" : typeof settings3.focusInstructions === "string" ? settings3.focusInstructions : "";\n  const legacyMode = reflectionSettingsToLegacyMode(settings3);`,
  },
  {
    token: `      reflectionSettingsByAgent: {\n        ...localSettings.reflectionSettingsByAgent ?? {},\n        [agentId]: {\n          trigger: settings3.trigger,\n          stepCount: settings3.stepCount,\n          merge: merge4,\n          mergeInstructions\n        }\n      }\n    }, workingDirectory);`,
    replacement: `      reflectionSettingsByAgent: {\n        ...localSettings.reflectionSettingsByAgent ?? {},\n        [agentId]: {\n          trigger: settings3.trigger,\n          stepCount: settings3.stepCount,\n          merge: merge4,\n          mergeInstructions,\n          model,\n          focusInstructions\n        }\n      }\n    }, workingDirectory);`,
  },
  {
    token: `      reflectionSettingsByAgent: {\n        ...globalSettings.reflectionSettingsByAgent ?? {},\n        [agentId]: {\n          trigger: settings3.trigger,\n          stepCount: settings3.stepCount,\n          merge: merge4,\n          mergeInstructions\n        }\n      }\n    });\n  }\n}\nvar DEFAULT_STEP_COUNT`,
    replacement: `      reflectionSettingsByAgent: {\n        ...globalSettings.reflectionSettingsByAgent ?? {},\n        [agentId]: {\n          trigger: settings3.trigger,\n          stepCount: settings3.stepCount,\n          merge: merge4,\n          mergeInstructions,\n          model,\n          focusInstructions\n        }\n      }\n    });\n  }\n}\nvar DEFAULT_STEP_COUNT`,
  },
  {
    token: `    merge_instructions: settings3.mergeInstructions\n  };\n}\nfunction resolveReflectionSettingsScope`,
    replacement: `    merge_instructions: settings3.mergeInstructions,\n    model: settings3.model ?? null,\n    focus_instructions: settings3.focusInstructions ?? "",\n    last_outcome: globalThis.__lcpReflectionLastOutcome(agentId)\n  };\n}\nfunction resolveReflectionSettingsScope`,
  },
  {
    token: `&& (settings3.merge_instructions === undefined || typeof settings3.merge_instructions === "string") && (c.scope === undefined`,
    replacement: `&& (settings3.merge_instructions === undefined || typeof settings3.merge_instructions === "string") && (settings3.model === undefined || settings3.model === null || typeof settings3.model === "string") && (settings3.focus_instructions === undefined || typeof settings3.focus_instructions === "string") && (c.scope === undefined`,
  },
  {
    token: `      mergeInstructions: parsed.settings.merge_instructions ?? currentSettings.mergeInstructions\n    }, {`,
    replacement: `      mergeInstructions: parsed.settings.merge_instructions ?? currentSettings.mergeInstructions,\n      model: parsed.settings.model === undefined ? currentSettings.model : parsed.settings.model,\n      focusInstructions: parsed.settings.focus_instructions === undefined ? currentSettings.focusInstructions : parsed.settings.focus_instructions\n    }, {`,
  },
  {
    token: `async function launchReflectionSubagent(options, dependencies4 = {}) {`,
    replacement: `async function __lcpLaunchReflectionSubagentInner(options, dependencies4 = {}) {`,
  },
  {
    token: `\n}\nvar AUTO_REFLECTION_DESCRIPTION = "Reflect on recent conversations", REFLECTION_AGENT_ID_WAIT_MS = 30000, reservedReflectionAgentIds, pendingReflectionLaunches, suppressedAutomaticReflections;`,
    replacement: `\n}\n// lcp-reflection-controls: all callers above and below this declaration resolve\n// here by function hoisting. The inner function has no caller-supplied completion\n// hook; completion is recorded at its existing onComplete finally block below.\nasync function launchReflectionSubagent(options, dependencies4 = {}) {\n  const reflectionSettings = options.reflectionSettings ?? getReflectionSettings(options.agentId);\n  options.reflectionSettings ??= reflectionSettings;\n  if (options.model == null && typeof reflectionSettings?.model === "string" && reflectionSettings.model.trim()) {\n    options.model = reflectionSettings.model;\n  }\n  const focusInstructions = typeof reflectionSettings?.focusInstructions === "string" ? reflectionSettings.focusInstructions : "";\n  if (focusInstructions.trim()) {\n    const focusSuffix = "\\n\\nAdditional user-provided reflection focus:\\n" + focusInstructions;\n    if (typeof options.reflectionPromptOverride === "string") {\n      options.reflectionPromptOverride += focusSuffix;\n    } else {\n      options.instruction = (typeof options.instruction === "string" ? options.instruction : "") + focusSuffix;\n    }\n  }\n  const outcome = (status, reason) => globalThis.__lcpRecordReflectionOutcome(options.agentId, {\n    status,\n    ...(reason === undefined ? {} : { reason }),\n    ...(typeof options.triggerSource === "string" ? { trigger_source: options.triggerSource } : {}),\n    ...(typeof options.model === "string" ? { model: options.model } : {})\n  });\n  try {\n    const result3 = await __lcpLaunchReflectionSubagentInner(options, dependencies4);\n    if (result3?.launched === true) {\n      outcome("launched");\n    } else {\n      outcome("skipped", result3?.reason);\n    }\n    return result3;\n  } catch (error5) {\n    outcome("failed", error5 instanceof Error ? error5.message : String(error5));\n    throw error5;\n  }\n}\nvar AUTO_REFLECTION_DESCRIPTION = "Reflect on recent conversations", REFLECTION_AGENT_ID_WAIT_MS = 30000, reservedReflectionAgentIds, pendingReflectionLaunches, suppressedAutomaticReflections;`,
  },
  {
    token: `        } finally {\n          releaseReflectionLaunch(agentId);\n        }\n      }\n    });\n    releaseOnComplete = true;`,
    replacement: `        } finally {\n          globalThis.__lcpRecordReflectionOutcome(agentId, {\n            status: success ? "completed" : "failed",\n            ...(!success && error5 !== undefined ? { reason: error5 instanceof Error ? error5.message : String(error5) } : {}),\n            trigger_source: triggerSource,\n            ...(typeof reflectionModel === "string" ? { model: reflectionModel } : typeof options.model === "string" ? { model: options.model } : {})\n          });\n          releaseReflectionLaunch(agentId);\n        }\n      }\n    });\n    releaseOnComplete = true;`,
  },
];

// The bundler renames these locals between releases (0.34.39: settings3, merge4, dependencies4,
// error5; 0.34.70: settings, merge3, dependencies, error4); the code around them is unchanged.
const REFLECTION_CONTROLS_BINDINGS = [
  {},
  { settings3: "settings", merge4: "merge3", dependencies4: "dependencies", error5: "error4" },
  { base2: "base", raw2: "raw", settings3: "settings", merge4: "merge3", dependencies4: "dependencies", error5: "error65" },
];
function renameBindings(text, renames) {
  return Object.entries(renames).reduce((out, [from, to]) => out.replace(new RegExp(`\\b${from}\\b`, "g"), to), text);
}
const REFLECTION_CONTROLS_VARIANTS = REFLECTION_CONTROLS_BINDINGS.map((renames) =>
  REFLECTION_CONTROLS_PATCHES_0_34_39.map(({ token, replacement }) => ({
    token: renameBindings(token, renames),
    replacement: renameBindings(replacement, renames),
  })));

// lcp-model-catalog: native provider catalogs are bundled, not /v1/models
// discovery. Match the two flattening sites atomically so the catalog used by
// both getBuiltinModels and provider execution receives the same metadata.
// These are the verified subscription proxy limits (f5f01c2), not public API
// limits. gpt-6.1-luna is intentionally omitted: upstream returned model_not_found.
const MODEL_CATALOG_PATCHES = [
  {
    token: '  ANTHROPIC_MODELS = flattenChatModelCatalog("anthropic", anthropic_default);',
    addition: `
  for (const family of ["opus", "sonnet"]) {
    const id = "claude-" + family + "-5-6";
    const previous = ANTHROPIC_MODELS["claude-" + family + "-5-5"];
    if (previous && !ANTHROPIC_MODELS[id]) ANTHROPIC_MODELS[id] = {
      ...previous, id, name: "Claude " + (family === "opus" ? "Opus" : "Sonnet") + " 5.6",
      contextWindow: 1000000, maxTokens: 128000
    };
  }
  // lcp-model-catalog: our Anthropic route (anthropic-claude-max-proxy models/specifications.py)
  // serves claude-haiku-5-5 with a 200k context and 65,536 completion tokens. Keep an upstream
  // entry's other metadata (0.34.70 ships one at 1M/128k) but clamp it to the route's limits.
  if (ANTHROPIC_MODELS["claude-haiku-5-5"] || ANTHROPIC_MODELS["claude-haiku-4-5"]) {
    ANTHROPIC_MODELS["claude-haiku-5-5"] = {
      ...(ANTHROPIC_MODELS["claude-haiku-5-5"] ?? ANTHROPIC_MODELS["claude-haiku-4-5"]),
      id: "claude-haiku-5-5", name: "Claude Haiku 5.5",
      contextWindow: 200000, maxTokens: 65536
    };
  }`,
  },
  {
    token: '  OPENAI_MODELS = flattenChatModelCatalog("openai", openai_default);',
    addition: `
  // lcp-model-catalog: use the ChatGPT upstream maximum, not its default. Terra is listed too:
  // 0.34.70 ships its own gpt-6.1-terra entry at the 272k default.
  for (const id of ["gpt-6-astra", "gpt-6-sol", "gpt-6-luna", "gpt-6.1-sol", "gpt-6.1-terra"]) {
    if (OPENAI_MODELS[id]) OPENAI_MODELS[id] = { ...OPENAI_MODELS[id], contextWindow: 872000 };
  }
  if (!OPENAI_MODELS["gpt-6.1-terra"] && OPENAI_MODELS["gpt-6.1-sol"]) {
    OPENAI_MODELS["gpt-6.1-terra"] = {
      ...OPENAI_MODELS["gpt-6.1-sol"],
      id: "gpt-6.1-terra", name: "GPT-6.1 Terra",
      cost: { input: 1, output: 5, cacheRead: 0.05, cacheWrite: 1.25,
        tiers: [{ inputTokensAbove: 272000, input: 2, output: 7.5, cacheRead: 0.1, cacheWrite: 2.5 }] },
      contextWindow: 872000, maxTokens: 128000
    };
  }
  // Visible, API-supported subscription identities from codex/models 0.167.0.
  // Metadata templates do not rewrite the requested upstream model identity.
  for (const [id, name, contextWindow] of [
    ["gpt-6.2-sol", "GPT-6.2 Sol", 872000],
    ["gpt-6.2-astra", "GPT-6.2 Astra", 872000],
    ["gpt-6.3-astra", "GPT-6.3 Astra", 872000]
  ]) {
    if (!OPENAI_MODELS[id] && OPENAI_MODELS["gpt-6.1-sol"]) {
      OPENAI_MODELS[id] = {
        ...OPENAI_MODELS["gpt-6.1-sol"], id, name, contextWindow, maxTokens: 128000,
        thinkingLevelMap: { off: null, minimal: null, low: "low", medium: "medium",
          high: "high", xhigh: "xhigh", max: "max" }
      };
    }
  }`,
  },
  {
    token: '  GOOGLE_MODELS = flattenChatModelCatalog("google", google_default);',
    addition: `
  // lcp-model-catalog: Antigravity Gemini 4 identities served by the lc-gemini
  // proxy chain (shim -> gateway -> CLIProxy). Limits are the proxy catalog's.
  if (GOOGLE_MODELS["gemini-3.8-flash"]) {
    for (const [id, name, maxTokens] of [
      ["gemini-4-neon-medium", "Gemini 4 Neon (Medium)", 65536],
      ["gemini-4-neon-high", "Gemini 4 Neon (High)", 1048576],
      ["gemini-4-argon-medium", "Gemini 4 Argon (Medium)", 65536],
      ["gemini-4-argon-high", "Gemini 4 Argon (High)", 1048576],
      ["gemini-4-hydrogen-medium", "Gemini 4 Hydrogen (Medium)", 262144],
      ["gemini-4-hydrogen-xhigh", "Gemini 4 Hydrogen (XHigh)", 1048576]
    ]) {
      if (!GOOGLE_MODELS[id]) {
        GOOGLE_MODELS[id] = { ...GOOGLE_MODELS["gemini-3.8-flash"], id, name, contextWindow: 1048576, maxTokens };
      }
    }
  }`,
  },
];

// lcp-retry-otid (letta-mobile-93cml): App Server retries refresh every input
// OTID, then HeadlessBackend.executeConversationTurn appends the user again.
// LocalStore only dedupes transcript entries by the newly allocated message ID.
// Keep local user identities across retries AND dedupe before allocating that
// ID. Use the terminal client's existing local-backend capability predicate;
// remote Letta requests still receive fresh OTIDs. Keep the positional image
// failure-policy remap, since approval/non-user identities still change.
// Search only the resident tail that pushLocalMessage already loads: retries
// happen seconds apart, while the original input is still resident. Do not
// read the full transcript or alter unread-head validation/repair state.
// Limitation: an input evicted from the resident tail (e.g. by compaction)
// is no longer deduped; there is deliberately no disk fallback.
const RETRY_OTID_REFRESH_TOKEN =
  `function refreshTurnInputOtidsForNewRequest(state2) {\n` +
  `  const refreshedMessages = refreshInputOtidsForNewRequest(state2.messages);\n` +
  `  return createTurnInputState(refreshedMessages, remapImageFailureModesByPosition(state2.messages, refreshedMessages, state2.imageFailureModesByMessageOtid));\n` +
  `}`;
const RETRY_OTID_REFRESH_REPLACEMENT =
  `function refreshTurnInputOtidsForNewRequest(state2) {\n` +
  `  const backendCapabilities = getBackend().capabilities;\n` +
  `  const retryFromPersistedLocalState = backendCapabilities.localModelCatalog && !backendCapabilities.remoteMemfs;\n` +
  `  const refreshedMessages = state2.messages.map((message2) =>\n` +
  `    retryFromPersistedLocalState && message2.role === "user" && message2.otid\n` +
  `      ? message2\n` +
  `      : refreshInputOtidsForNewRequest([message2])[0]);\n` +
  `  return createTurnInputState(refreshedMessages, remapImageFailureModesByPosition(state2.messages, refreshedMessages, state2.imageFailureModesByMessageOtid));\n` +
  `}`;
const RETRY_OTID_PERSIST_VARIANTS = ["message", "message2"].map((binding) => ({
  pattern: new RegExp(
    String.raw`  appendUserLocalMessage\(conversationId, agentId, ${binding}\) \{\n` +
    String.raw`    const conversation = this\.ensureConversation\(conversationId, agentId\);\n` +
    String.raw`    const (date[0-9]*) = this\.currentLocalMessageDate\(\);`,
    "g",
  ),
  replacement: (date) =>
    `  appendUserLocalMessage(conversationId, agentId, ${binding}) {\n` +
    `    const conversation = this.ensureConversation(conversationId, agentId);\n` +
    `    const otid = optionalString3(${binding}.otid ?? ${binding}.client_message_id);\n` +
    `    if (otid) {\n` +
    `      const existing = this.residentLocalMessagesForConversation(conversation.id, agentId)\n` +
    `        .find((stored) => stored.role === "user" && stored.otid === otid);\n` +
    `      if (existing) return existing;\n` +
    `    }\n` +
    `    const ${date} = this.currentLocalMessageDate();`,
}));

// lcp-agent-lazyload (letta-mobile-gxooq): LocalStore fills this.agents once, at App
// Server start (loadFromStorage), and afterwards only with agents THIS process creates.
// Subagents are created by their own process and written to agents/<id>.json, so an
// App Server that started earlier answers "Agent not found" for them on
// listConversationMessages / listAgentMessages (strictAgentAccess), and the subagent
// view shows "message.list native command unsuccessful". refreshAgentRecordFromStorage
// now loads an agent it has never seen from that same file (same normalization, same
// mtime bookkeeping as loadFromStorage), and the two read paths consult it before
// refusing. Nothing is created: an agent with no file is still "not found".
const AGENT_LAZYLOAD_REFRESH_TOKEN =
  `  refreshAgentRecordFromStorage(agentId) {\n` +
  `    const existing = this.agents.get(agentId);\n` +
  `    if (!this.storageDir || !existing)\n` +
  `      return existing;`;
const AGENT_LAZYLOAD_REFRESH_REPLACEMENT =
  `  refreshAgentRecordFromStorage(agentId) {\n` +
  `    const existing = this.agents.get(agentId);\n` +
  `    if (this.storageDir && !existing && typeof agentId === "string" && agentId) {\n` +
  `      const mtimeMs = this.agentRecordFileMtimeMs(agentId);\n` +
  `      if (mtimeMs === undefined)\n` +
  `        return existing;\n` +
  `      try {\n` +
  `        const raw = readJsonFile2(join20(this.storageDir, "agents", \`\${encodePathSegment(agentId)}.json\`));\n` +
  `        const agent = normalizeAgentRecord(raw, this.defaultAgentModel);\n` +
  `        if (!agent || agent.id !== agentId)\n` +
  `          return existing;\n` +
  `        this.agents.set(agentId, agent);\n` +
  `        this.recordAgentRecordMtime(agentId, mtimeMs);\n` +
  `        return agent;\n` +
  `      } catch {\n` +
  `        return existing;\n` +
  `      }\n` +
  `    }\n` +
  `    if (!this.storageDir || !existing)\n` +
  `      return existing;`;
const AGENT_LAZYLOAD_LIST_CONVERSATION_TOKEN =
  `    if (this.strictAgentAccess && !conversation?.agent_free && !this.agents.has(agentId)) {\n` +
  `      throw new LocalBackendNotFoundError("Agent", agentId);\n` +
  `    }`;
const AGENT_LAZYLOAD_LIST_CONVERSATION_REPLACEMENT =
  `    if (this.strictAgentAccess && !conversation?.agent_free && !this.refreshAgentRecordFromStorage(agentId)) {\n` +
  `      throw new LocalBackendNotFoundError("Agent", agentId);\n` +
  `    }`;
const AGENT_LAZYLOAD_LIST_AGENT_TOKEN =
  `  listAgentMessages(agentId, body) {\n` +
  `    if (this.strictAgentAccess && !this.agents.has(agentId)) {`;
const AGENT_LAZYLOAD_LIST_AGENT_REPLACEMENT =
  `  listAgentMessages(agentId, body) {\n` +
  `    if (this.strictAgentAccess && !this.refreshAgentRecordFromStorage(agentId)) {`;

// lcp-conversation-list-mtime (letta-mobile-w4sqr): listConversations calls
// refreshLoadedConversationRecordsFromStorage on EVERY list, and
// refreshConversationRecordFromStorage readFileSyncs every loaded conversation.json only to
// compare the text with conversationRecordJsonByKey: ~2,400 synchronous reads (~37 ms) per
// list on the App Server's single event loop. Agent records already skip on an mtime stamp;
// conversations had none. Now a stat taken BEFORE each read is stamped with the exact text
// that read returned, and the refresh skips the read only when the file's (mtimeMs, ctimeMs,
// size, ino) still equal the stamp AND the cached text is still the stamped text. So:
//  - any write by this process (persistConversationState, cacheConversationRecord, or a
//    future write site) replaces the cached text and invalidates the stamp by itself, and any
//    write by another process moves mtime/ctime; either way the stock read runs;
//  - a missing stat, a missing stamp, a parse/key mismatch or a read error all take the stock
//    read path unchanged, including evicting resident messages when the JSON really changed;
//  - a file modified within RACY_WINDOW_MS of the stat is never stamped (git's "racily clean"
//    rule), so a same-size rewrite inside one timestamp tick cannot hide behind the stamp.
// One anchor spans the scan read, the refresh and the scan's statSync5 call, so all three
// bindings the replacement uses (join22, readFileSync9, statSync5) are proven in scope, and
// drift skips the whole patch.
const CONVERSATION_LIST_MTIME_TOKEN =
  `  loadConversationRecordFromDir(conversationDir) {\n` +
  `    try {\n` +
  `      const recordJson = readFileSync9(join22(conversationDir, "conversation.json"), "utf8");\n` +
  `      const conversation = parsePersistedLocalConversation(recordJson, (id2) => this.executionAgentIdForConversation(id2));\n` +
  `      if (!conversation)\n` +
  `        return;\n` +
  `      return this.cacheConversationRecord(conversationDir, conversation, {\n` +
  `        recordJson\n` +
  `      });\n` +
  `    } catch {\n` +
  `      return;\n` +
  `    }\n` +
  `  }\n` +
  `  refreshConversationRecordFromStorage(key) {\n` +
  `    const existing = this.conversations.get(key);\n` +
  `    const metadata = this.transcriptMetadataByConversationKey.get(key);\n` +
  `    const conversationDir = metadata?.conversationDir ?? this.conversationDirForKey(key);\n` +
  `    if (!conversationDir)\n` +
  `      return existing;\n` +
  `    try {\n` +
  `      const recordJson = readFileSync9(join22(conversationDir, "conversation.json"), "utf8");\n` +
  `      const cachedJson = this.conversationRecordJsonByKey.get(key);\n` +
  `      if (existing && cachedJson === recordJson)\n` +
  `        return existing;\n` +
  `      const conversation = parsePersistedLocalConversation(recordJson, (id2) => this.executionAgentIdForConversation(id2));\n` +
  `      if (!conversation)\n` +
  `        return existing;\n` +
  `      const loadedKey = this.conversationKey(conversation.id, conversation.agent_id);\n` +
  `      if (loadedKey !== key)\n` +
  `        return existing;\n` +
  `      if (existing && cachedJson !== undefined) {\n` +
  `        this.evictResidentHeadMessages(key, this.localMessagesByConversationKey.get(key) ?? []);\n` +
  `        this.localMessagesByConversationKey.delete(key);\n` +
  `        this.loadedConversationKeys.delete(key);\n` +
  `        this.tailResidentConversationKeys.delete(key);\n` +
  `        this.residentTailStartIndexByConversationKey.delete(key);\n` +
  `        this.unreadTranscriptHeadBytesByKey.delete(key);\n` +
  `      }\n` +
  `      return this.cacheConversationRecord(conversationDir, conversation, {\n` +
  `        forceRefresh: true,\n` +
  `        recordJson\n` +
  `      });\n` +
  `    } catch {\n` +
  `      return existing;\n` +
  `    }\n` +
  `  }\n` +
  `  loadConversationRecordsFromStorage() {\n` +
  `    if (this.conversationRecordsScanned)\n` +
  `      return;\n` +
  `    this.conversationRecordsScanned = true;\n` +
  `    const conversationsDir = this.conversationsDir();\n` +
  `    if (!conversationsDir || !existsSync15(conversationsDir))\n` +
  `      return;\n` +
  `    let entries;\n` +
  `    try {\n` +
  `      entries = readdirSync3(conversationsDir);\n` +
  `    } catch {\n` +
  `      return;\n` +
  `    }\n` +
  `    for (const entry of entries) {\n` +
  `      const conversationDir = join22(conversationsDir, entry);\n` +
  `      try {\n` +
  `        if (!statSync5(conversationDir).isDirectory())`;
const CONVERSATION_LIST_MTIME_STAMP_METHODS =
  `  lcpConversationRecordStat(recordPath) {\n` +
  `    const statStartedAtMs = Date.now();\n` +
  `    try {\n` +
  `      const stats = statSync5(recordPath);\n` +
  `      return { mtimeMs: stats.mtimeMs, ctimeMs: stats.ctimeMs, size: stats.size, ino: stats.ino, statStartedAtMs };\n` +
  `    } catch {\n` +
  `      return;\n` +
  `    }\n` +
  `  }\n` +
  `  lcpRememberConversationRecordStamp(key, recordPath, stat, recordJson) {\n` +
  `    const RACY_WINDOW_MS = 2000;\n` +
  `    const stamps = this.lcpConversationRecordStampByKey ??= new Map;\n` +
  `    if (!stat || Math.max(stat.mtimeMs, stat.ctimeMs) > stat.statStartedAtMs - RACY_WINDOW_MS) {\n` +
  `      stamps.delete(key);\n` +
  `      return;\n` +
  `    }\n` +
  `    stamps.set(key, { recordPath, mtimeMs: stat.mtimeMs, ctimeMs: stat.ctimeMs, size: stat.size, ino: stat.ino, recordJson });\n` +
  `  }\n` +
  `  lcpConversationRecordStampMatches(key, recordPath, stat, cachedJson) {\n` +
  `    const stamp = this.lcpConversationRecordStampByKey?.get(key);\n` +
  `    if (!stamp || !stat || cachedJson === undefined)\n` +
  `      return false;\n` +
  `    return stamp.recordJson === cachedJson && stamp.recordPath === recordPath && stamp.mtimeMs === stat.mtimeMs && stamp.ctimeMs === stat.ctimeMs && stamp.size === stat.size && stamp.ino === stat.ino;\n` +
  `  }\n`;
const CONVERSATION_LIST_MTIME_REPLACEMENT =
  CONVERSATION_LIST_MTIME_STAMP_METHODS +
  `  loadConversationRecordFromDir(conversationDir) {\n` +
  `    try {\n` +
  `      const recordPath = join22(conversationDir, "conversation.json");\n` +
  `      const recordStat = this.lcpConversationRecordStat(recordPath);\n` +
  `      const recordJson = readFileSync9(recordPath, "utf8");\n` +
  `      const conversation = parsePersistedLocalConversation(recordJson, (id2) => this.executionAgentIdForConversation(id2));\n` +
  `      if (!conversation)\n` +
  `        return;\n` +
  `      const cached = this.cacheConversationRecord(conversationDir, conversation, {\n` +
  `        recordJson\n` +
  `      });\n` +
  `      this.lcpRememberConversationRecordStamp(this.conversationKey(conversation.id, conversation.agent_id), recordPath, recordStat, recordJson);\n` +
  `      return cached;\n` +
  `    } catch {\n` +
  `      return;\n` +
  `    }\n` +
  `  }\n` +
  `  refreshConversationRecordFromStorage(key) {\n` +
  `    const existing = this.conversations.get(key);\n` +
  `    const metadata = this.transcriptMetadataByConversationKey.get(key);\n` +
  `    const conversationDir = metadata?.conversationDir ?? this.conversationDirForKey(key);\n` +
  `    if (!conversationDir)\n` +
  `      return existing;\n` +
  `    try {\n` +
  `      const recordPath = join22(conversationDir, "conversation.json");\n` +
  `      const cachedJson = this.conversationRecordJsonByKey.get(key);\n` +
  `      const recordStat = this.lcpConversationRecordStat(recordPath);\n` +
  `      if (existing && this.lcpConversationRecordStampMatches(key, recordPath, recordStat, cachedJson))\n` +
  `        return existing;\n` +
  `      const recordJson = readFileSync9(recordPath, "utf8");\n` +
  `      this.lcpRememberConversationRecordStamp(key, recordPath, recordStat, recordJson);\n` +
  `      if (existing && cachedJson === recordJson)\n` +
  `        return existing;\n` +
  CONVERSATION_LIST_MTIME_TOKEN.slice(
    CONVERSATION_LIST_MTIME_TOKEN.indexOf(`      const conversation = parsePersistedLocalConversation(recordJson, (id2) => this.executionAgentIdForConversation(id2));\n      if (!conversation)\n        return existing;`),
  );

const SETTLE_BUG_LITERAL =
  `this.store.settleInterruptedToolCalls(conversationId, {\n` +
  `        reason: TURN_DID_NOT_COMPLETE\n` +
  `      });`;

const SETTLE_FIX_LITERAL =
  `this.store.settleInterruptedToolCalls(conversationId, {\n` +
  `        agentId: body?.agent_id ?? this.store?.resolveAgentIdForConversation?.(conversationId),\n` +
  `        reason: TURN_DID_NOT_COMPLETE\n` +
  `      });`;

// lcp-9pn: letta-code 0.26.2 can construct Anthropic/Bedrock thinking
// settings as `{ type: "disabled", budget_tokens: N }` when callers pass both
// `--no-reasoner`/`enable_reasoner=false` and `max_reasoning_tokens`. Anthropic
// rejects that strict schema with:
//   thinking.disabled.budget_tokens: Extra inputs are not permitted
// Only enabled thinking accepts budget_tokens; adaptive/disabled must omit it.
const THINKING_SETTINGS_BUG_LITERAL =
  `thinking = {\n` +
  `        type: updateArgs?.enable_reasoner === false ? "disabled" : "enabled",\n` +
  `        ...typeof updateArgs?.max_reasoning_tokens === "number" && {\n` +
  `          budget_tokens: updateArgs.max_reasoning_tokens\n` +
  `        }\n` +
  `      };`;

const THINKING_SETTINGS_FIX_LITERAL =
  `thinking = {\n` +
  `        type: updateArgs?.enable_reasoner === false ? "disabled" : "enabled",\n` +
  `        ...updateArgs?.enable_reasoner !== false && {\n` +
  `          budget_tokens: typeof updateArgs?.max_reasoning_tokens === "number"\n` +
  `            ? updateArgs.max_reasoning_tokens\n` +
  `            : Math.floor(Number(process.env.LETTA_CODE_THINKING_BUDGET_TOKENS || 10000))\n` +
  `        }\n` +
  `      };`;

const THINKING_HELPERS =
  `globalThis.__lcpFixThinking = globalThis.__lcpFixThinking || ((payload) => {\n` +
  `  if (!payload || typeof payload !== "object" || !payload.thinking || typeof payload.thinking !== "object") return payload;\n` +
  `  const next = { ...payload, thinking: { ...payload.thinking } };\n` +
  `  if (next.thinking.type === "enabled" && typeof next.thinking.budget_tokens !== "number") {\n` +
  `    next.thinking.budget_tokens = Number(process.env.LETTA_CODE_THINKING_BUDGET_TOKENS || 10000);\n` +
  `  }\n` +
  `  if (next.thinking.type !== "enabled" && "budget_tokens" in next.thinking) {\n` +
  `    delete next.thinking.budget_tokens;\n` +
  `  }\n` +
  `  return next;\n` +
  `});\n` +
  `globalThis.__lcpFixModelSettings = globalThis.__lcpFixModelSettings || ((payload) => {\n` +
  `  if (!payload || typeof payload !== "object" || !payload.thinking || typeof payload.thinking !== "object") return payload;\n` +
  `  const next = { ...payload, thinking: { ...payload.thinking } };\n` +
  `  if (next.thinking.type === "enabled" && typeof next.thinking.budget_tokens !== "number") {\n` +
  `    next.thinking.budget_tokens = Number(process.env.LETTA_CODE_THINKING_BUDGET_TOKENS || 10000);\n` +
  `  }\n` +
  `  if (next.thinking.type !== "enabled" && "budget_tokens" in next.thinking) {\n` +
  `    delete next.thinking.budget_tokens;\n` +
  `  }\n` +
  `  return next;\n` +
  `});\n`;

const ANTHROPIC_CREATE_LITERAL =
  `client.messages.create({ ...params, stream: true }, requestOptions)`;

const ANTHROPIC_CREATE_FIX_LITERAL =
  `client.messages.create({ ...globalThis.__lcpFixThinking(params), stream: true }, requestOptions)`;

const ANTHROPIC_STREAM_LITERAL =
  `this.client.beta.messages.stream({ ...params }, options)`;

const ANTHROPIC_STREAM_FIX_LITERAL =
  `this.client.beta.messages.stream({ ...globalThis.__lcpFixThinking(params) }, options)`;

const MODEL_SETTINGS_RETURN_LITERAL = `return modelSettings;`;
const MODEL_SETTINGS_RETURN_FIX_LITERAL = `return globalThis.__lcpFixModelSettings(modelSettings);`;

const EFFECTIVE_AGENT_MODEL_SETTINGS_LITERAL =
  `model_settings: {\n` +
  `      ...agent2.model_settings,\n` +
  `      ...conversationModelSettings2 ?? {},\n` +
  `      ...typeof conversationRecord.context_window_limit === "number" ? { context_window_limit: conversationRecord.context_window_limit } : {}\n` +
  `    }`;

const EFFECTIVE_AGENT_MODEL_SETTINGS_FIX_LITERAL =
  `model_settings: globalThis.__lcpFixModelSettings({\n` +
  `      ...agent2.model_settings,\n` +
  `      ...conversationModelSettings2 ?? {},\n` +
  `      ...typeof conversationRecord.context_window_limit === "number" ? { context_window_limit: conversationRecord.context_window_limit } : {}\n` +
  `    })`;

const THINKING_REQUEST_GUARD_PATTERN =
  /  if \((options\d*)\?\.metadata\) \{\n    const userId = \1\.metadata\.user_id;/g;

/**
 * @param {string} options the captured binding name
 * @returns {string}
 */
function thinkingRequestGuardInsert(options) {
  return (
    `  if (params.thinking && params.thinking.type !== "enabled" && "budget_tokens" in params.thinking) {\n` +
    `    delete params.thinking.budget_tokens;\n` +
    `  }\n` +
    `  if (${options}?.metadata) {\n` +
    `    const userId = ${options}.metadata.user_id;`
  );
}

// lcp-7kk: universal chokepoint guard.
//
// The per-builder guard above (lcp-9pn) only covers ONE of the several bundled
// `buildAnthropicParams` copies — the anchor it keys on (`const userId =
// options3.metadata.user_id` at a specific indent) matches a single copy. The
// live `local_backend_error` turns send `thinking: { type:"disabled",
// budget_tokens: N }` from a path that copy never sees, so Anthropic rejects
// every continuation with:
//   thinking.disabled.budget_tokens: Extra inputs are not permitted
//
// Rather than chase which of N minified builder copies produced the param, we
// normalize at the real Anthropic send chokepoints: request paths use
// `(client.)(beta.)messages.create({ ...params, ... }, ...)`, while tool-runner
// streaming paths use `(client.)beta.messages.stream({ ...params }, ...)`. The
// bundle's send-path variable is `params` (not `requestParams`). We route
// `params` through a normalizer that strips every non-`type` key from a
// non-enabled `thinking` block and adds a conservative budget to enabled
// thinking when upstream forgot one. The `messages.create/stream({ ` prefixes
// scope the rewrite to Anthropic SDK sends only — the positional
// `conversations.messages.create(id, body, ...)` Letta calls don't match.
const THINKING_CHOKEPOINT_TOKEN = `messages.create({ ...params,`;
const THINKING_CHOKEPOINT_REPLACEMENT = `messages.create({ ...globalThis.__lcpFixThinking(params),`;
const THINKING_STREAM_CHOKEPOINT_TOKEN = `messages.stream({ ...params`;
const THINKING_STREAM_CHOKEPOINT_REPLACEMENT = `messages.stream({ ...globalThis.__lcpFixThinking(params)`;

// Injected once at the top of letta.js. Idempotent and surgical, matching
// Anthropic's strict thinking schema:
//   - "disabled" permits ZERO sibling keys → reduce to { type:"disabled" }.
//     (This is the exact shape that triggers the live error:
//      thinking.disabled.budget_tokens: Extra inputs are not permitted)
//   - "adaptive" permits `display` but NOT `budget_tokens` → drop only
//     budget_tokens, keep display.
//   - "enabled" requires budget_tokens. Some subagent-spawn paths construct
//     `{ type:"enabled" }` with no budget, which Anthropic rejects with
//     `thinking.enabled.budget_tokens: Field required`; add a conservative
//     default at the same chokepoint.
// Returns the original object when nothing needs changing (no allocation, no
// behavior change for healthy requests).
const THINKING_HELPER_DEFINITION =
  `globalThis.__lcpFixThinking = globalThis.__lcpFixThinking || function (p) {\n` +
  `  try {\n` +
  `    const t = p && p.thinking;\n` +
  `    if (t && typeof t === "object" && typeof t.type === "string") {\n` +
  `      if (t.type === "enabled" && typeof t.budget_tokens !== "number") {\n` +
  `        const configured = Number(process.env.LETTA_CODE_THINKING_BUDGET_TOKENS || 10000);\n` +
  `        const budget = Number.isFinite(configured) && configured > 0 ? Math.floor(configured) : 10000;\n` +
  `        return { ...p, thinking: { ...t, budget_tokens: budget } };\n` +
  `      }\n` +
  `      if (t.type === "disabled" && Object.keys(t).length > 1) {\n` +
  `        return { ...p, thinking: { type: "disabled" } };\n` +
  `      }\n` +
  `      if (t.type !== "enabled" && "budget_tokens" in t) {\n` +
  `        const { budget_tokens, ...rest } = t;\n` +
  `        return { ...p, thinking: rest };\n` +
  `      }\n` +
  `    }\n` +
  `  } catch {}\n` +
  `  return p;\n` +
  `};\n`;

// lcp-0u15: local backend can persist `agent.model_settings.thinking` before
// the request reaches the Anthropic SDK chokepoint. Subagents inherit those
// settings through LocalStore/effectiveAgentForConversation; if a model preset
// contributed only `{ type: "enabled" }`, the later provider turn fails with
// `thinking.enabled.budget_tokens: Field required`. Normalize model_settings at
// storage and merge boundaries as the same schema-safe fallback used for SDK
// requests.
const MODEL_SETTINGS_HELPER_DEFINITION =
  `globalThis.__lcpFixModelSettings = globalThis.__lcpFixModelSettings || function (m) {\n` +
  `  try {\n` +
  `    const t = m && m.thinking;\n` +
  `    if (t && typeof t === "object" && typeof t.type === "string") {\n` +
  `      if (t.type === "enabled" && typeof t.budget_tokens !== "number") {\n` +
  `        const configured = Number(process.env.LETTA_CODE_THINKING_BUDGET_TOKENS || 10000);\n` +
  `        const budget = Number.isFinite(configured) && configured > 0 ? Math.floor(configured) : 10000;\n` +
  `        return { ...m, thinking: { ...t, budget_tokens: budget } };\n` +
  `      }\n` +
  `      if (t.type === "disabled" && Object.keys(t).length > 1) {\n` +
  `        return { ...m, thinking: { type: "disabled" } };\n` +
  `      }\n` +
  `      if (t.type !== "enabled" && "budget_tokens" in t) {\n` +
  `        const { budget_tokens, ...rest } = t;\n` +
  `        return { ...m, thinking: rest };\n` +
  `      }\n` +
  `    }\n` +
  `  } catch {}\n` +
  `  return m;\n` +
  `};\n`;

const MODEL_SETTINGS_RETURN_TOKEN = `  return modelSettings;\n}`;
const MODEL_SETTINGS_RETURN_REPLACEMENT = `  return globalThis.__lcpFixModelSettings(modelSettings);\n}`;

const EFFECTIVE_AGENT_SETTINGS_TOKEN =
  `    model_settings: {\n` +
  `      ...agent2.model_settings,\n` +
  `      ...conversationModelSettings2 ?? {},\n` +
  `      ...typeof conversationRecord.context_window_limit === "number" ? { context_window_limit: conversationRecord.context_window_limit } : {}\n` +
  `    }`;

const EFFECTIVE_AGENT_SETTINGS_REPLACEMENT =
  `    model_settings: globalThis.__lcpFixModelSettings({\n` +
  `      ...agent2.model_settings,\n` +
  `      ...conversationModelSettings2 ?? {},\n` +
  `      ...typeof conversationRecord.context_window_limit === "number" ? { context_window_limit: conversationRecord.context_window_limit } : {}\n` +
  `    })`;

// lcp-taqw: local model discovery can register vision-capable OpenAI-compatible
// models with input:["text"] even when the model id clearly maps to a vision
// family (Claude, Gemini, GPT, LLaVA, etc.). Later tool-result converters gate
// Read(image) pixels behind `model.input.includes("image")`; when discovery
// under-reports the capability, the converter emits only `(see attached image)`.
// Patch the single registeredModelToPiModel() seam so every downstream provider
// converter sees the same corrected input capabilities. Limit this to local
// backend mode so remote/Constellation model declarations remain authoritative.
// Vision model identification is DATA, not code: the shim owns the pattern
// list in lib/model-catalog.ts (VISION_MODEL_PATTERNS) and exports it into
// LETTA_VISION_MODELS (comma-separated, case-insensitive substrings) at
// startup, which this spawned CLI process inherits. The regex below is only
// a fallback for processes launched outside the shim (manual CLI runs).
// To add a vision model: edit VISION_MODEL_PATTERNS once, or set
// SHIM_VISION_MODELS_EXTRA on the service unit — no edit here needed.
const LOCAL_VISION_INPUT_HELPER_DEFINITION =
  `globalThis.__lcpFixLocalVisionInput = globalThis.__lcpFixLocalVisionInput || function (providerName, modelId, input) {\n` +
  `  try {\n` +
  `    const current = Array.isArray(input) ? input : ["text"];\n` +
  `    if (current.includes("image")) return current;\n` +
  `    if (process.env.LETTA_LOCAL_BACKEND_EXPERIMENTAL !== "1" && !process.env.LETTA_LOCAL_BACKEND_DIR) return current;\n` +
  `    const haystack = (String(providerName || "") + "/" + String(modelId || "")).toLowerCase();\n` +
  `    const envList = String(process.env.LETTA_VISION_MODELS || "")\n` +
  `      .split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);\n` +
  `    if (envList.length > 0) {\n` +
  `      if (envList.some((p) => haystack.includes(p)) || /\\bvl\\b/.test(haystack)) {\n` +
  `        return [...current, "image"];\n` +
  `      }\n` +
  `    } else if (/llava|vision|\\bvl\\b|qwen-vl|qwen2-vl|qwen2\\.5-vl|opus|sonnet|haiku|claude|fable|gpt-|gpt5|gemini|grok|minimax/i.test(haystack)) {\n` +
  `      return [...current, "image"];\n` +
  `    }\n` +
  `  } catch {}\n` +
  `  return Array.isArray(input) ? input : ["text"];\n` +
  `};\n`;

const LOCAL_VISION_INPUT_VARIANTS = [
  { token: `input: input.model.input,`, replacement: `input: globalThis.__lcpFixLocalVisionInput(input.providerName, input.model.id, input.model.input),` },
  { token: `input: input2.model.input,`, replacement: `input: globalThis.__lcpFixLocalVisionInput(input2.providerName, input2.model.id, input2.model.input),` },
];

// lcp-qi2f: the INBOUND user-image gate. toChatMessages(messages, supportsImages)
// computes supportsImages = `model.input.includes("image")` at the request-build
// site. For custom/discovered lmstudio handles (e.g. lmstudio/opus-4-8) the
// resolved model.input may NOT include "image" even though the model is
// vision-capable — so user-attached images are replaced with
// "(image omitted: model does not support images)" before reaching the model.
// The LOCAL_VISION_INPUT patch above fixes model.input at the construction
// site, but this request-build site can read a model object that bypassed it.
// Patch the gate directly to also honor the vision-model id check, reusing the
// same helper (it accepts an input array and returns one including "image").
// The model binding is `model` in 0.34.39 and `model2` in 0.34.70 (a top-level `model` now exists).
const VISION_GATE_VARIANTS = ["model", "model2"].map((model) => ({
  token: `toChatMessages(messages, ${model}.input.includes("image"))`,
  replacement: `toChatMessages(messages, globalThis.__lcpFixLocalVisionInput(undefined, ${model}.id, ${model}.input).includes("image"))`,
}));

// lcp-qi2f: the ACTUAL inbound-user-image gate. downgradeUnsupportedImages(
// messages, model) replaces user image blocks with NON_VISION_USER_IMAGE_
// PLACEHOLDER ("(image omitted: model does not support images)") whenever
// `model.input.includes("image")` is false — a SEPARATE path from the
// toChatMessages gate above, and the one that strips images Emmanuel attaches.
// Rewrite its early-return guard to honor the vision-model id check via the
// same helper. Anchored on the unique function signature so we only touch
// this site.
const DOWNGRADE_IMAGES_VARIANTS = ["model", "model2"].map((model) => ({
  token: `function downgradeUnsupportedImages(messages, ${model}) {\n  if (${model}.input.includes("image")) {`,
  replacement: `function downgradeUnsupportedImages(messages, ${model}) {\n  if (globalThis.__lcpFixLocalVisionInput(undefined, ${model}.id, ${model}.input).includes("image")) {`,
}));

/** The one variant whose token occurs exactly once while no other variant occurs at all, else null. */
function uniqueVariant(source, variants) {
  const counts = variants.map(({ token }) => countOccurrences(source, token));
  return counts.reduce((sum, count) => sum + count, 0) === 1 ? variants[counts.indexOf(1)] : null;
}

// lcp-taqw: executeSingleDecision() emitted `tool_return_message` stream
// chunks with getDisplayableToolReturn(toolResult.toolReturn). That helper is
// intentionally text-only for UI display, so the local store appended a
// toolResult containing just `[Image: file.png]` and then ignored the later raw
// batch result as a duplicate. Preserve the raw multimodal tool return on the
// stream chunk; projection layers can still stringify it for UI, while the next
// model turn keeps the image block.
// The bundler suffixes colliding local names (toolResult -> toolResult2 in
// 0.34.x), so accept either spelling and keep the replacement matching it.
const MULTIMODAL_TOOL_RETURN_VARIANTS = ["toolResult", "toolResult2"].map((name) => ({
  token: `tool_return: getDisplayableToolReturn(${name}.toolReturn),`,
  replacement: `tool_return: ${name}.toolReturn,`,
}));

// lcp-taqw: normalizeOutgoingApprovalMessages() validates tool returns before
// sending approval turns back into the local backend. Its built-in
// isToolReturnContent() only accepts local stored image blocks shaped
// `{type:"image", mimeType, data}`, while Read(image) returns Anthropic-style
// legacy blocks shaped `{type:"image", source:{type:"base64", media_type,
// data}}`. Without preserving that legacy shape, coerceToolReturnContent()
// falls back to normalizeToolReturnText(), which keeps only `[Image: file.png]`
// and drops the pixels before applyApprovalResults() can persist them. Keep the
// legacy shape here because applyApprovalResults()->toolResultContentFromUnknown
// is the seam that converts legacy `source` blocks into local `mimeType/data`.
const TOOL_RETURN_CONTENT_HELPER_DEFINITION =
  `globalThis.__lcpCoerceToolReturnContent = globalThis.__lcpCoerceToolReturnContent || function (value) {\n` +
  `  try {\n` +
  `    if (typeof value === "string") return value;\n` +
  `    if (Array.isArray(value)) {\n` +
  `      const out = [];\n` +
  `      for (const part of value) {\n` +
  `        if (!part || typeof part !== "object") return normalizeToolReturnText(value);\n` +
  `        if (part.type === "text" && typeof part.text === "string") {\n` +
  `          out.push({ type: "text", text: part.text });\n` +
  `          continue;\n` +
  `        }\n` +
  `        if (part.type === "image" && typeof part.data === "string" && typeof part.mimeType === "string") {\n` +
  `          out.push({ type: "image", mimeType: part.mimeType, data: part.data });\n` +
  `          continue;\n` +
  `        }\n` +
  `        const source = part.type === "image" && part.source && typeof part.source === "object" ? part.source : null;\n` +
  `        if (source && source.type === "base64" && typeof source.media_type === "string" && typeof source.data === "string") {\n` +
  `          out.push({ type: "image", source: { type: "base64", media_type: source.media_type, data: source.data } });\n` +
  `          continue;\n` +
  `        }\n` +
  `        return normalizeToolReturnText(value);\n` +
  `      }\n` +
  `      return out;\n` +
  `    }\n` +
  `  } catch {}\n` +
  `  return isToolReturnContent(value) ? value : normalizeToolReturnText(value);\n` +
  `};\n`;

const TOOL_RETURN_CONTENT_VARIANTS = [
  {
    token: `function coerceToolReturnContent(value) {
  if (isToolReturnContent(value))
    return asSdkToolReturn(value);
  return normalizeToolReturnText(value);
}`,
    replacement: `function coerceToolReturnContent(value) {
  return asSdkToolReturn(globalThis.__lcpCoerceToolReturnContent(value));
}`,
  },
  {
    token: `function coerceToolReturnContent(value) {
  if (isToolReturnContent(value))
    return value;
  return normalizeToolReturnText(value);
}`,
    replacement: `function coerceToolReturnContent(value) {
  return globalThis.__lcpCoerceToolReturnContent(value);
}`,
  },
  {
    token: `function coerceToolReturnContent(value) {
  if (isToolReturnContent2(value))
    return value;
  return normalizeToolReturnText(value);
}`,
    replacement: `function coerceToolReturnContent(value) {
  return globalThis.__lcpCoerceToolReturnContent(value);
}`,
  },
];

// lcp-8e41: restore the native image generation tool clobbered by divergent
// patch-loader history. Patch the bundled local tool registry and model default
// allowlists so agents can call image generation through the normal tool
// pipeline without spending quota in startup/tests.
const GENERATE_IMAGE_TOOL_HELPER_DEFINITION =
  `globalThis.__lcpAddGenerateImageTool = globalThis.__lcpAddGenerateImageTool || function (toolDefinitions, defineToolFn) {\n` +
  `  if (!toolDefinitions || typeof toolDefinitions !== "object" || toolDefinitions.generate_image) return toolDefinitions;\n` +
  `  const schema = {\n` +
  `    type: "object",\n` +
  `    additionalProperties: false,\n` +
  `    properties: {\n` +
  `      prompt: { type: "string", description: "Detailed description of the image to generate." },\n` +
  `      size: { type: "string", enum: ["1024x1024", "1024x1536", "1536x1024"], description: "Output dimensions. Defaults to 1024x1024." },\n` +
  `      quality: { type: "string", enum: ["low", "medium", "high"], description: "Generation quality. Defaults to medium." },\n` +
  `      model: { type: "string", description: "Image model handle. Defaults to gpt-image-2." },\n` +
  `      output_dir: { type: "string", description: "Directory where the generated image should be saved. Defaults to .letta/generated-images under the current working directory." }\n` +
  `    },\n` +
  `    required: ["prompt"]\n` +
  `  };\n` +
  `  const description = "Generate an image from a text prompt using the local max proxy image endpoint. Saves the image to disk and returns the artifact path, metadata, and an inline image block.";\n` +
  `  async function generateImage(args) {\n` +
  `    const prompt = typeof args?.prompt === "string" ? args.prompt.trim() : "";\n` +
  `    if (!prompt) throw new Error("prompt required");\n` +
  `    const size = typeof args?.size === "string" && ["1024x1024", "1024x1536", "1536x1024"].includes(args.size) ? args.size : "1024x1024";\n` +
  `    const quality = typeof args?.quality === "string" && ["low", "medium", "high"].includes(args.quality) ? args.quality : "medium";\n` +
  `    const model = typeof args?.model === "string" && args.model.trim() ? args.model.trim() : "gpt-image-2";\n` +
  `    const endpoint = process.env.LETTA_IMAGE_GENERATION_URL || process.env.OPENAI_IMAGES_BASE_URL && process.env.OPENAI_IMAGES_BASE_URL.replace(/\\/$/, "") + "/images/generations" || "http://127.0.0.1:8082/v1/images/generations";\n` +
  `    const response = await fetch(endpoint, {\n` +
  `      method: "POST",\n` +
  `      headers: { "content-type": "application/json", "authorization": "Bearer " + (process.env.LETTA_IMAGE_GENERATION_API_KEY || process.env.OPENAI_API_KEY || "dummy") },\n` +
  `      body: JSON.stringify({ model, prompt, size, quality, n: 1, response_format: "b64_json" })\n` +
  `    });\n` +
  `    if (!response.ok) {\n` +
  `      const detail = await response.text().catch(() => "");\n` +
  `      throw new Error("image generation failed: HTTP " + response.status + (detail ? " " + detail.slice(0, 500) : ""));\n` +
  `    }\n` +
  `    const payload = await response.json();\n` +
  `    const first = payload && Array.isArray(payload.data) ? payload.data[0] : undefined;\n` +
  `    const b64 = first && typeof first.b64_json === "string" ? first.b64_json : undefined;\n` +
  `    if (!b64) throw new Error("image generation response did not include data[0].b64_json");\n` +
  `    const fs = await import("node:fs/promises");\n` +
  `    const path = await import("node:path");\n` +
  `    const crypto = await import("node:crypto");\n` +
  `    const outputDir = typeof args?.output_dir === "string" && args.output_dir.trim() ? args.output_dir.trim() : path.join(process.cwd(), ".letta", "generated-images");\n` +
  `    await fs.mkdir(outputDir, { recursive: true });\n` +
  `    const digest = crypto.createHash("sha256").update(prompt + "\\0" + Date.now().toString() + "\\0" + b64.slice(0, 64)).digest("hex").slice(0, 16);\n` +
  `    const filePath = path.join(outputDir, "generated-" + digest + ".png");\n` +
  `    await fs.writeFile(filePath, Buffer.from(b64, "base64"));\n` +
  `    const meta = { path: filePath, mime_type: "image/png", model, size, quality, prompt };\n` +
  `    return {\n` +
  `      content: [\n` +
  `        { type: "text", text: JSON.stringify(meta, null, 2) },\n` +
  `        { type: "image", source: { type: "base64", media_type: "image/png", data: b64 } }\n` +
  `      ],\n` +
  `      details: meta\n` +
  `    };\n` +
  `  }\n` +
  `  return { ...toolDefinitions, generate_image: defineToolFn({ schema, description, impl: generateImage }) };\n` +
  `};\n`;

const TOOL_DEFINITIONS_ASSIGN_TOKEN = `  TOOL_DEFINITIONS = toolDefinitions;\n});`;
const TOOL_DEFINITIONS_ASSIGN_REPLACEMENT =
  `  TOOL_DEFINITIONS = globalThis.__lcpAddGenerateImageTool(toolDefinitions, defineTool);\n});`;

// Anchor only on the LAST entry before the array close. The entry preceding
// "Write" drifts across letta.js versions (was "TaskUpdate", is now
// "TodoWrite"), so do NOT depend on it — match `"Write"\n];` and insert
// generate_image after it. (lcp-htu3 bundle-drift guard.)
const DEFAULT_TOOLS_TOKEN =
  `  "Write"\n` +
  `];`;
const DEFAULT_TOOLS_REPLACEMENT =
  `  "Write",\n` +
  `  "generate_image"\n` +
  `];`;

const DEFAULT_TOOLS_INDENTED_TOKEN =
  `    "Write"\n` +
  `  ];`;
const DEFAULT_TOOLS_INDENTED_REPLACEMENT =
  `    "Write",\n` +
  `    "generate_image"\n` +
  `  ];`;

const OPENAI_TOOLS_TOKEN =
  `  "ApplyPatch",\n` +
  `  "UpdatePlan"\n` +
  `];`;
const OPENAI_TOOLS_REPLACEMENT =
  `  "ApplyPatch",\n` +
  `  "UpdatePlan",\n` +
  `  "generate_image"\n` +
  `];`;

const OPENAI_TOOLS_INDENTED_TOKEN =
  `    "ApplyPatch",\n` +
  `    "UpdatePlan"\n` +
  `  ];`;
const OPENAI_TOOLS_INDENTED_REPLACEMENT =
  `    "ApplyPatch",\n` +
  `    "UpdatePlan",\n` +
  `    "generate_image"\n` +
  `  ];`;

// letta-code >= 0.32.17 (lcp-htu3 drift, 2026-09-24): the flat DEFAULT_TOOLS /
// OPENAI_DEFAULT_TOOLS arrays were replaced by TOOLSET_CATALOG.<id>.tools in
// src/tools/toolset-catalog.ts (8-space entries, `      ]` close, no `;`). One
// anchor per toolset whose last entry is stable: default ends "Write", codex
// ends "ApplyPatch","UpdatePlan", letta ends "ViewImage","UpdatePlan". Each is
// verified unique in 0.32.17 and absent in 0.32.3, so both bundles keep
// registering generate_image in every default toolset.
const TOOLSET_CATALOG_DEFAULT_TOKEN =
  `        "Write"\n` +
  `      ]`;
const TOOLSET_CATALOG_DEFAULT_REPLACEMENT =
  `        "Write",\n` +
  `        "generate_image"\n` +
  `      ]`;
const TOOLSET_CATALOG_CODEX_TOKEN =
  `        "ApplyPatch",\n` +
  `        "UpdatePlan"\n` +
  `      ]`;
const TOOLSET_CATALOG_CODEX_REPLACEMENT =
  `        "ApplyPatch",\n` +
  `        "UpdatePlan",\n` +
  `        "generate_image"\n` +
  `      ]`;
const TOOLSET_CATALOG_LETTA_TOKEN =
  `        "ViewImage",\n` +
  `        "UpdatePlan"\n` +
  `      ]`;
const TOOLSET_CATALOG_LETTA_REPLACEMENT =
  `        "ViewImage",\n` +
  `        "UpdatePlan",\n` +
  `        "generate_image"\n` +
  `      ]`;

// lcp-aioi8-p1 (patch #18): system-prompt dirty-check write.
//
// `persistCompiledSystemPrompt` rewrites the full ~670KB system-prompt.json on
// EVERY message append (it is called unconditionally at the end of
// persistConversationState), even when the compiled prompt is byte-identical.
// Patch: serialize once, compare against a per-conversation-key memo of the
// last-written JSON string (globalThis.__lcpSysPromptJson, injected after the
// shebang), and return without touching disk when unchanged. `deleteAgent` not
// clearing the memo is harmless — one string per live conversation key,
// bounded, and small relative to the writes being removed.
//
// The anchor is the entire method body through the writeFileSync17 tail; the
// tail's template literal contains a REAL newline (see SETTLE_BUG_LITERAL
// pattern note), hence the explicit "\n" split below. Verified unique in
// letta-code 0.27.22 — the loader additionally enforces exactly-one occurrence
// at apply time (fail-open skip otherwise).
const SYS_PROMPT_MEMO_HELPER_DEFINITION =
  "globalThis.__lcpSysPromptJson = globalThis.__lcpSysPromptJson || new Map();\n";

// The three fs bindings are numbered by the minifier and renumber on most releases, so they
// are captured rather than spelled. Everything else here is the behaviour being replaced.
const SYS_PROMPT_ATOMIC_PATTERN =
  /  persistCompiledSystemPrompt\(conversationId, agentId\) \{\n    if \(!this\.storageDir\)\n      return;\n    const (key[A-Za-z0-9]*) = this\.conversationKey\(conversationId, agentId\);\n    const prompt = this\.compiledSystemPromptByConversationKey\.get\(\1\);\n    if \(!prompt\)\n      return;\n    const conversationDir = (join\d+)\(this\.storageDir, "conversations", encodePathSegment\(\1\)\);\n    (mkdirSync\d+)\(conversationDir, \{ recursive: true \}\);\n    (writeLocalJson)\(\2\(conversationDir, "system-prompt\.json"\), prompt\);\n  \}/g;

const SYS_PROMPT_PERSIST_PATTERN =
  /  persistCompiledSystemPrompt\(conversationId, agentId\) \{\n    if \(!this\.storageDir\)\n      return;\n    const (key[A-Za-z0-9]*) = this\.conversationKey\(conversationId, agentId\);\n    const prompt = this\.compiledSystemPromptByConversationKey\.get\(\1\);\n    if \(!prompt\)\n      return;\n    const conversationDir = (join\d+)\(this\.storageDir, "conversations", encodePathSegment\(\1\)\);\n    (mkdirSync\d+)\(conversationDir, \{ recursive: true \}\);\n    (writeFileSync\d+)\(\2\(conversationDir, "system-prompt\.json"\), `\$\{JSON\.stringify\(prompt, null, 2\)\}\n`\);\n  \}/g;

/**
 * @param {string} join
 * @param {string} mkdirSync
 * @param {string} writeFileSync
 * @returns {string}
 */
function sysPromptPersistReplacement(key, join, mkdirSync, writeFileSync) {
  return (
    "  persistCompiledSystemPrompt(conversationId, agentId) {\n" +
    "    if (!this.storageDir)\n" +
    "      return;\n" +
    `    const ${key} = this.conversationKey(conversationId, agentId);\n` +
    `    const prompt = this.compiledSystemPromptByConversationKey.get(${key});\n` +
    "    if (!prompt)\n" +
    "      return;\n" +
    "    const json = JSON.stringify(prompt, null, 2);\n" +
    `    if (globalThis.__lcpSysPromptJson.get(${key}) === json)\n` +
    "      return;\n" +
    `    const conversationDir = ${join}(this.storageDir, "conversations", encodePathSegment(${key}));\n` +
    `    ${mkdirSync}(conversationDir, { recursive: true });\n` +
    (writeFileSync === "writeLocalJson"
      ? `    writeLocalJson(${join}(conversationDir, "system-prompt.json"), prompt);\n`
      : `    ${writeFileSync}(${join}(conversationDir, "system-prompt.json"), json + "\\n");\n`) +
    `    globalThis.__lcpSysPromptJson.set(${key}, json);\n` +
    "  }"
  );
}

// lcp-aioi8-p2 (patch #19): dehydrate the persisted-message dedupe map.
//
// `persistedMessageByMessageIdByConversationKey` holds a structuredClone of
// EVERY message ever persisted per conversation (multi-hundred-MB clone graphs
// on large transcripts). Its only value-read site is the dedupe check in
// appendConversationSessionMessageEntry, which compares via
// JSON.stringify(a) === JSON.stringify(b) (localMessagesHaveSameSnapshot).
// Do NOT evict entries (a miss falls through the guard and appends a duplicate
// transcript line) — DEHYDRATE them: store the JSON string instead of the
// clone, and compare stored-string === JSON.stringify(message). Semantics are
// identical because the original comparator is stringify-equality and
// structuredClone preserves key order.
//
// The three sub-replacements below MUST apply atomically — a partial apply
// changes the type of the map values for only some writers/readers and breaks
// dedupe. The bulk-rebuild anchor is deliberately the full multi-line
// `new Map(Array.from(...))` literal: the bare token `cloneLocalMessage(message)`
// occurs more than once in the bundle and must never be used as an anchor.
const CLONE_MAP_BULK_TOKEN =
  "    this.persistedMessageByMessageIdByConversationKey.set(key, new Map(Array.from(transcript.messageById, ([messageId, message]) => [\n" +
  "      messageId,\n" +
  "      cloneLocalMessage(message)\n" +
  "    ])));";

const CLONE_MAP_BULK_REPLACEMENT =
  "    this.persistedMessageByMessageIdByConversationKey.set(key, new Map(Array.from(transcript.messageById, ([messageId, message]) => [\n" +
  "      messageId,\n" +
  "      JSON.stringify(message)\n" +
  "    ])));";
// letta-code >= 0.32.17 renamed the local to `transcript2` (2026-09-24). Same
// site, same shape; the apply block accepts whichever variant matches once.
const CLONE_MAP_BULK_TOKEN_V2 = CLONE_MAP_BULK_TOKEN.replaceAll("transcript.messageById", "transcript2.messageById");
const CLONE_MAP_BULK_REPLACEMENT_V2 = CLONE_MAP_BULK_REPLACEMENT.replaceAll("transcript.messageById", "transcript2.messageById");
const renamedBulkBindings = (source) => source.replace("set(key,", "set(key3,").replace(/\bmessage\b/g, "message2");

const CLONE_MAP_APPEND_TOKEN =
  ".set(entry.message.id, cloneLocalMessage(entry.message));";

const CLONE_MAP_APPEND_REPLACEMENT =
  ".set(entry.message.id, JSON.stringify(entry.message));";

const CLONE_MAP_COMPARE_VARIANTS = [
  ["localMessagesHaveSameSnapshot(persistedMessage, message)", "persistedMessage === JSON.stringify(message)"],
  ["localMessagesHaveSameSnapshot(persistedMessage, message2)", "persistedMessage === JSON.stringify(message2)"],
];

// lcp-oaiap: the OpenAI-compatible API (/v1/chat/completions and /v1/responses)
// aborts a turn the moment the runtime reports WAITING_ON_APPROVAL, replacing
// the agent's real answer with a canned "this API does not support" note.
//
// That is a RACE, not a capability gate. With auto-approval configured the
// runtime passes briefly through WAITING_ON_APPROVAL, then approves and runs the
// tool: the on-disk conversation holds the toolCall, a toolResult with
// isError:false, and a correct final assistant message -- all written AFTER the
// HTTP response was already finished with the canned text. Verified 2026-09-04
// with `echo HELLO_FROM_TOOL`: local-conv-270 ends with "Exact output:
// HELLO_FROM_TOOL" while the API returned the approval note. /v1/responses is
// the same code path (it emits status:"incomplete" plus the same note), so this
// is not fixable by switching surfaces.
//
// Ignore the transient status instead of finishing. A genuinely stuck approval
// stays bounded by the existing OPENAI_TURN_TIMEOUT_MS (15 min) backstop, which
// reports an honest timeout rather than a false capability claim.
// Set LETTA_OPENAI_API_APPROVAL_BAIL=1 to restore stock bail-out behavior.
const OPENAI_APPROVAL_BAIL_TOKEN = `if (status === "WAITING_ON_APPROVAL") {`;
const OPENAI_APPROVAL_BAIL_REPLACEMENT =
  `if (status === "WAITING_ON_APPROVAL" && globalThis.__lcpOpenAiApprovalBail()) {`;
const OPENAI_APPROVAL_BAIL_HELPER =
  `globalThis.__lcpOpenAiApprovalBail = globalThis.__lcpOpenAiApprovalBail || function () {\n` +
  `  return process.env.LETTA_OPENAI_API_APPROVAL_BAIL === "1";\n` +
  `};\n`;

// lcp-otid — persist the streamed assistant otid on the durable record.
//
// letta-code already mints a stable per-segment id for streamed assistant text
// (`provider-assistant-<segmentIndex>-<uuid>`, via otidForContentSegment) and
// emits it as `otid` on every assistant_message delta; mobile sees it prefixed
// as `cm-stream-provider-assistant-...`. The durable write does NOT keep it:
// toLocalAssistantMessage stores responseId, model, provider and usage, so the
// stored row shares no identifier with the stream that produced it.
//
// Clients are therefore forced to pair the streamed row with the settled row by
// matching their text, and that fails the instant a stream drops its tail: both
// rows stay on screen and the reply renders twice. Measured on device
// 2026-09-11 — streamed 368 characters against a stored 369, a single missing
// "?" was enough to duplicate a reply.
//
// The user path already persists its otid, which is exactly why user messages
// have a key and assistant messages do not. This closes that asymmetry. The
// local-message event carries the record that is about to be persisted, and it
// arrives on the same generator that owns `assistantOtids`, after the deltas
// that minted them — so the ids are stamped in place, with no global state and
// no cross-talk between concurrent conversations.
// The bundle's minifier names this binding `event` in 0.30.x and `event2` in
// 0.29.x, so the stamp is tried against both spellings and the first that
// matches exactly once wins. Everything else about the site is identical.
// letta-code >= 0.32.17 (2026-09-24): the generator no longer owns an
// `assistantOtids` map (upstream streams and stores the same ui-msg-*:assistant:N
// id, so the stream/durable identity gap this patch closes is gone there). The
// stamp site still matches, so reference the map defensively: `typeof` makes a
// missing binding a no-op (the helper returns the message unchanged for a
// falsy map) instead of a ReferenceError that failed EVERY turn with
// `local_backend_error: assistantOtids is not defined`.
const OTID_STAMP_VARIANTS = ["event", "event2"].map((binding) => ({
  token: `            yield createLocalMessageChunk(${binding}.message);`,
  replacement:
    `            yield createLocalMessageChunk(globalThis.__lcpStampAssistantOtids(${binding}.message, typeof assistantOtids === "undefined" ? undefined : assistantOtids));`,
}));

// toLocalAssistantMessage names every field it keeps, so a stamped otid has to
// be named here too or the durable write drops it again.
const OTID_PERSIST_VARIANTS = ["message", "message2"].map((binding) => ({
  token: `    usage: ${binding}.usage ?? emptyLocalUsage(),`,
  replacement: `    ...${binding}.otid ? { otid: ${binding}.otid } : {},\n` +
    `    usage: ${binding}.usage ?? emptyLocalUsage(),`,
}));

const OTID_HELPER =
  `globalThis.__lcpStampAssistantOtids = globalThis.__lcpStampAssistantOtids || function (message, otids) {\n` +
  `  try {\n` +
  `    if (!message || typeof message !== "object") return message;\n` +
  `    if (!otids || typeof otids.values !== "function") return message;\n` +
  `    const byIndex = {};\n` +
  `    for (const [index, value] of otids.entries()) {\n` +
  `      if (typeof value === "string" && value.length > 0) byIndex[String(index)] = value;\n` +
  `    }\n` +
  `    const indexes = Object.keys(byIndex).map(Number).sort((a, b) => a - b);\n` +
  `    if (indexes.length === 0) return message;\n` +
  `    if (typeof message.otid !== "string" || message.otid.length === 0) {\n` +
  `      message.otid = byIndex[String(indexes[0])];\n` +
  `    }\n` +
  `    const metadata =\n` +
  `      message.metadata && typeof message.metadata === "object"\n` +
  `        ? message.metadata\n` +
  `        : (message.metadata = {});\n` +
  `    if (!metadata.segment_otids || typeof metadata.segment_otids !== "object") {\n` +
  `      metadata.segment_otids = byIndex;\n` +
  `    }\n` +
  `    return message;\n` +
  `  } catch {\n` +
  `    return message;\n` +
  `  }\n` +
  `};\n`;

// Persisting the otid is only half of it: the history projection rebuilds
// assistant frames from the stored record and names every field it emits, so
// without this the client reading history still sees no identity and falls back
// to matching text. The segment index the projection is flushing is the same
// index the otid was minted under, so the lookup is exact even when one stored
// reply projects into several assistant frames.
const OTID_PROJECT_TOKEN =
  `    messages.push({\n` +
  `      id: isFirst ? message.id : \`\${message.id}:assistant:\${pendingTextStartIndex}\`,\n` +
  `      date,\n` +
  `      agent_id: agentId,\n` +
  `      conversation_id: conversationId,\n` +
  `      message_type: "assistant_message",\n` +
  `      role: "assistant",\n` +
  `      content: pendingTextContent\n` +
  `    });`;

const OTID_PROJECT_REPLACEMENT =
  `    messages.push({\n` +
  `      id: isFirst ? message.id : \`\${message.id}:assistant:\${pendingTextStartIndex}\`,\n` +
  `      date,\n` +
  `      agent_id: agentId,\n` +
  `      conversation_id: conversationId,\n` +
  `      message_type: "assistant_message",\n` +
  `      role: "assistant",\n` +
  `      ...globalThis.__lcpSegmentOtid(message, pendingTextStartIndex, isFirst),\n` +
  `      content: pendingTextContent\n` +
  `    });`;

const OTID_PROJECT_HELPER =
  `globalThis.__lcpSegmentOtid = globalThis.__lcpSegmentOtid || function (message, segmentIndex, isFirst) {\n` +
  `  try {\n` +
  `    const segments = message && message.metadata && message.metadata.segment_otids;\n` +
  `    const fromIndex =\n` +
  `      segments && typeof segments === "object" ? segments[String(segmentIndex)] : undefined;\n` +
  `    const otid = typeof fromIndex === "string" && fromIndex.length > 0\n` +
  `      ? fromIndex\n` +
  `      : isFirst && typeof message?.otid === "string" && message.otid.length > 0\n` +
  `        ? message.otid\n` +
  `        : undefined;\n` +
  `    return otid ? { otid } : {};\n` +
  `  } catch {\n` +
  `    return {};\n` +
  `  }\n` +
  `};\n`;

// lcp-clr: conversation-scoped last-run timestamp; lcp-clr-x adds a
// cross-conversation fallback when the in-flight conversation is empty.
//
// Upstream bug (letta-code >= 0.27.x, the listener warmup path): the
// agent-info system reminder renders
//   `- **Last message**: <ts> (<relative>)`
// from `agent.last_run_completion`, which the local backend derives inside
// `projectAgent()` from the agent's hardcoded `default` conversation:
//
//   const defaultConversation = this.findConversation("default", record.id);
//   const lastRunCompletion =
//     defaultConversation?.last_message_at ?? defaultConversation?.updated_at ?? null;
//
// So in any non-default conversation the reminder reports the `default`
// conversation's timestamp — and the relative-time formatter then says
// "55 days ago" for a conversation the user opened 30 seconds ago. Cloud
// `last_run_completion` is genuinely agent-scoped (the cloud backend's only
// notion of a run is per-agent), so `projectAgent` is defensible as written;
// the bug is that the reminder's read site in the listen path always asks
// for the agent-scoped value even when the in-flight conversation is in
// scope. Half conversation-scoped, half agent-scoped.
//
// The single listen-path site that builds `listenAgentMetadata` already has
// `getBackend()`, `agentId`, and the in-flight `conversationId` in scope —
// `conversationId` is then passed straight into `buildListenReminderContext`
// a few lines below — so we route the timestamp through a helper that
// prefers the conversation's own `last_message_at` / `updated_at`,
// then falls back to the most-recent OTHER conversation on this agent when
// this conversation is still empty (lcp-clr-x), and otherwise returns
// `kind: "none"` so the renderer can say "No previous messages" honestly.
//
// Why the cross-conv fallback (lcp-clr-x): a brand-new conversation opened
// mid-session has no `last_message_at`, but the user may have meaningful
// continuity in a sibling conversation that started 42 minutes ago. We
// don't want to surface that as "Last message in this conversation" (a
// lie) or as "No previous messages" (technically true, useless). The
// helper returns a structured object `{ kind, last_message_at,
// conversation_id, summary }` so the renderer can emit a SECOND line:
//   - **Most recent activity**: <ts> (<relative>) in <conversation_id>.
// The banner's primary `Last message:` line still reads "No previous
// messages in this conversation" in the cross-conv case — we never let
// the sibling-conv timestamp masquerade as THIS conversation's.
//
// Interactive path coverage: the same bug exists in the React
// state-setting sites at ~515437 and ~515495 (the `setAgentLastRunAt`
// callers), but both feed `hasSentAgentInfo`-gated values that never
// reach the reminder in the same turn the listen path runs. Subsequent
// turns get the React-state value (still a bare ISO string from
// `agent.last_run_completion`); the renderer normalizes that to
// `kind: "this"` so interactive-path behaviour is preserved.
//
// Fail-safe: the helper swallows every error and returns
// `kind: "none"` on failure. Renderer normalization treats any string
// `lastRunAt` (legacy interactive-path output) as `kind: "this"`, so
// even if the helper is missing the renderer still produces the
// upstream banner. No bead exists for either fix — the repo's beads DB
// is currently schema-skewed (v65 DB vs v53 binary), so the fix is
// tracked only in git.
const CONVERSATION_LAST_RUN_TOKEN =
  `      if (!runtime.reminderState.hasSentAgentInfo && cachedAgent) {\n` +
  `        listenAgentMetadata = {\n` +
  `          name: cachedAgent.name ?? null,\n` +
  `          description: cachedAgent.description ?? null,\n` +
  `          lastRunAt: cachedAgent.last_run_completion ?? null\n` +
  `        };\n` +
  `      }`;

const CONVERSATION_LAST_RUN_REPLACEMENT =
  `      if (!runtime.reminderState.hasSentAgentInfo && cachedAgent) {\n` +
  `        listenAgentMetadata = {\n` +
  `          name: cachedAgent.name ?? null,\n` +
  `          description: cachedAgent.description ?? null,\n` +
  `          lastRunAt: await globalThis.__lcpConversationLastRunAt(getBackend(), agentId, conversationId, cachedAgent.last_run_completion ?? null)\n` +
  `        };\n` +
  `      }`;

// Returns a structured object so the renderer can dispatch by kind.
//   { kind: "this",   last_message_at, conversation_id, summary }
//   { kind: "recent", last_message_at, conversation_id, summary }
//   { kind: "none",   last_message_at: null, conversation_id: null, summary: null }
//
// `agentFallback` (the buggy `agent.last_run_completion`) is no longer
// surfaced — returning it was the original bug. Cross-conv fallback uses
// `listConversations({ agent_id, limit: 5 })` which is already
// pre-sorted descending by `last_message_at` in the local backend
// (`src/backend/local/local-conversations.ts:listLocalConversations`).
// `limit: 5` is one disk scan; cheap for the cold-start path.
const CONVERSATION_LAST_RUN_HELPER_DEFINITION =
  `globalThis.__lcpConversationLastRunAt = globalThis.__lcpConversationLastRunAt || async function (backend, agentId, conversationId) {\n` +
  `  const noneResult = () => ({ kind: "none", last_message_at: null, conversation_id: null, summary: null });\n` +
  `  try {\n` +
  `    if (!backend || typeof backend.retrieveConversation !== "function" ||\n` +
  `        typeof conversationId !== "string" || conversationId === "" || conversationId === "default") {\n` +
  `      return noneResult();\n` +
  `    }\n` +
  `    const conversation = await backend.retrieveConversation(conversationId, agentId);\n` +
  `    if (conversation && typeof conversation === "object") {\n` +
  `      const stamp = conversation.last_message_at ?? conversation.updated_at ?? null;\n` +
  `      if (typeof stamp === "string" && !Number.isNaN(Date.parse(stamp))) {\n` +
  `        return { kind: "this", last_message_at: stamp, conversation_id: conversationId, summary: conversation.summary ?? null };\n` +
  `      }\n` +
  `    }\n` +
  `    // lcp-clr-x: in-flight conversation is empty or un-stamped. Surface\n` +
  `    // the most-recent sibling conversation on the same agent instead of\n` +
  `    // claiming nothing happened. limit=5 caps the file scan; the local\n` +
  `    // backend pre-sorts desc by last_message_at.\n` +
  `    if (backend && typeof backend.listConversations === "function" && typeof agentId === "string" && agentId !== "") {\n` +
  `      const recent = await backend.listConversations({ agent_id: agentId, limit: 5 });\n` +
  `      if (Array.isArray(recent)) {\n` +
  `        const sibling = recent.find((c) => c && typeof c === "object" && c.id !== conversationId && typeof c.last_message_at === "string" && !Number.isNaN(Date.parse(c.last_message_at)));\n` +
  `        if (sibling) {\n` +
  `          return { kind: "recent", last_message_at: sibling.last_message_at, conversation_id: sibling.id, summary: sibling.summary ?? null };\n` +
  `        }\n` +
  `      }\n` +
  `    }\n` +
  `  } catch {}\n` +
  `  return noneResult();\n` +
  `};\n`;

// lcp-clr-x: rewrite buildAgentInfo so it dispatches on the structured
// object shape returned by the helper. The interactive path still sets
// `lastRunAt` to a bare ISO string; we normalize that to `{ kind: "this",
// last_message_at: <str> }` so one branch path covers both shapes.
//
// The renderer change is the only place that reads `agentInfo.lastRunAt`,
// so patching this single function is sufficient — the reminder-build
// chain is `buildSharedReminderParts({ agent: { lastRunAt, ... } })` →
// `buildAgentInfo(options)` and no other consumer inspects this field.
// `getRelativeTime` is a sibling function in the same source file, in
// scope wherever buildAgentInfo is.
const BUILD_AGENT_INFO_TOKEN =
  `function buildAgentInfo(options) {\n` +
  `  try {\n` +
  `    const { agentInfo, conversationId } = options;\n` +
  `    let lastRunInfo = "No previous messages";\n` +
  `    if (agentInfo.lastRunAt) {\n` +
  `      try {\n` +
  `        const lastRunDate = new Date(agentInfo.lastRunAt);\n` +
  `        const localLastRun = lastRunDate.toLocaleString();\n` +
  `        const relativeTime = getRelativeTime(agentInfo.lastRunAt);\n` +
  `        lastRunInfo = \`\${localLastRun} (\${relativeTime})\`;\n` +
  `      } catch {\n` +
  `        lastRunInfo = "(failed to parse last run time)";\n` +
  `      }\n` +
  `    }\n` +
  `    const showMemoryDir = (() => {\n` +
  `      try {\n` +
  `        return isLocalBackendEnvEnabled() || settingsManager.isMemfsEnabled(agentInfo.id);\n` +
  `      } catch {\n` +
  `        return false;\n` +
  `      }\n` +
  `    })();`;

const BUILD_AGENT_INFO_REPLACEMENT =
  `function buildAgentInfo(options) {\n` +
  `  try {\n` +
  `    const { agentInfo, conversationId } = options;\n` +
  `    // Normalize: legacy interactive-path callers pass a bare ISO string;\n` +
  `    // the new lcp-clr helper passes a structured object. Treat strings\n` +
  `    // as kind:"this" so one branch path covers both shapes.\n` +
  `    const lastRunRaw = typeof agentInfo.lastRunAt === "string" && agentInfo.lastRunAt\n` +
  `      ? { kind: "this", last_message_at: agentInfo.lastRunAt, conversation_id: conversationId ?? null, summary: null }\n` +
  `      : (agentInfo.lastRunAt && typeof agentInfo.lastRunAt === "object" ? agentInfo.lastRunAt : { kind: "none", last_message_at: null, conversation_id: null, summary: null });\n` +
  `    const lastRunInfo = globalThis.__lcpFormatLastRun(lastRunRaw);\n` +
  `    const showMemoryDir = (() => {\n` +
  `      try {\n` +
  `        return isLocalBackendEnvEnabled() || settingsManager.isMemfsEnabled(agentInfo.id);\n` +
  `      } catch {\n` +
  `        return false;\n` +
  `      }\n` +
  `    })();`;

// Renderer formatter. Dispatches on `kind` and emits the full
// "Last message:" line text. For `kind: "recent"` it returns two
// concatenated lines (the renderer places them after the bullet row
// in the existing template). For all other kinds it returns a single
// line. The wrapped `try/catch` keeps the reminder building even when
// a sibling conversation object is malformed.
//
// The string-concatenation at the bottom matches the original builder's
// `return \`...${lastRunInfo}...\`;` shape — same `lastRunInfo` variable
// gets the same interpolated position, so no other line needs to move.
const BUILD_AGENT_INFO_HELPER_DEFINITION =
  `globalThis.__lcpFormatLastRun = globalThis.__lcpFormatLastRun || function (lastRun) {\n` +
  `  try {\n` +
  `    if (!lastRun || typeof lastRun !== "object") return "No previous messages";\n` +
  `    if (lastRun.kind !== "this" && lastRun.kind !== "recent" && lastRun.kind !== "none") return "No previous messages";\n` +
  `    const fmtLine = (stamp) => {\n` +
  `      const d = new Date(stamp);\n` +
  `      if (Number.isNaN(d.getTime())) return "No previous messages";\n` +
  `      const local = d.toLocaleString();\n` +
  `      const relative = getRelativeTime(stamp);\n` +
  `      return \`\${local} (\${relative})\`;\n` +
  `    };\n` +
  `    if (lastRun.kind === "this") {\n` +
  `      return lastRun.last_message_at ? fmtLine(lastRun.last_message_at) : "No previous messages";\n` +
  `    }\n` +
  `    if (lastRun.kind === "none") {\n` +
  `      return "No previous messages";\n` +
  `    }\n` +
  `    // kind === "recent": primary line says THIS conversation is empty;\n` +
  `    // second line attributes the recency to the sibling conv by id.\n` +
  `    const primary = "No previous messages in this conversation";\n` +
  `    const sibling = fmtLine(lastRun.last_message_at);\n` +
  `    const targetId = lastRun.conversation_id ? \` in \${lastRun.conversation_id}\` : "";\n` +
  `    return \`\${primary}\\n- **Most recent activity**: \${sibling}\${targetId}\`;\n` +
  `  } catch {\n` +
  `    return "(failed to parse last run time)";\n` +
  `  }\n` +
  `};\n`;

let appliedOnce = false;

/**
 * Exact-occurrence regex match, the pattern counterpart of [countOccurrences].
 *
 * Some anchors differ between releases only in minifier-generated binding names —
 * `join39` against `join34`, `options3` against `options` — which drifts the literal without
 * changing a line of behaviour. Capturing those names instead of hard-coding them keeps one
 * anchor working across releases, while the uniqueness check that follows is the same
 * fail-open guard an exact literal gets.
 *
 * @param {string} source
 * @param {RegExp} pattern global-flagged
 * @returns {RegExpMatchArray | null} the only match, or null when it did not match exactly once
 */
function matchOnce(source, pattern) {
  const matches = [...source.matchAll(pattern)];
  return matches.length === 1 ? matches[0] : null;
}

/**
 * Exact-occurrence counter used for anchor uniqueness assertions. A drifted
 * anchor that happens to match an unintended second site would otherwise be
 * patched silently at the wrong location; patches that declare an expected
 * count of 1 are skipped (fail-open) when the count differs.
 *
 * @param {string} source
 * @param {string} token
 * @returns {number}
 */
function countOccurrences(source, token) {
  return source.split(token).length - 1;
}

function retryOtid(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // Both changes must land together: stable OTIDs alone do not stop appends,
  // and dedupe alone cannot recognize the refreshed identities of a retry.
  {
    const refreshCount = countOccurrences(patched, RETRY_OTID_REFRESH_TOKEN);
    const persistMatches = RETRY_OTID_PERSIST_VARIANTS.flatMap((variant) => {
      return [...patched.matchAll(variant.pattern)].map((match) => ({ variant, token: match[0], date: match[1] }));
    });
    const persistCount = persistMatches.length;
    if (refreshCount === 1 && persistCount === 1) {
      const persist = persistMatches[0];
      patched = patched.replace(RETRY_OTID_REFRESH_TOKEN, RETRY_OTID_REFRESH_REPLACEMENT);
      patched = patched.replace(persist.token, persist.variant.replacement(persist.date));
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: lcp-retry-otid anchors matched refresh=${refreshCount} persist=${persistCount}, ` +
        `expected exactly 1 each, in ${path} — skipping atomically; local retries may duplicate user prompts\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

// Newer stores load unknown records on demand. Require both strict read paths and
// the cold-load implementation before retiring the old transform for this bundle.
function hasNativeAgentLoading(source) {
  const start = source.indexOf("  loadAgentRecord(agentId) {");
  if (start < 0) return false;
  const end = source.indexOf("\n  }", start);
  const body = source.slice(start, end);
  return end > start &&
    body.includes("if (!this.storageDir)\n      return existing;") &&
    body.includes("if (mtimeMs === undefined)\n      return existing;") &&
    body.includes('"agents", `${encodePathSegment(agentId)}.json`') &&
    body.includes("normalizeAgentRecord(raw, this.defaultAgentModel)") &&
    body.includes(".id !== agentId)") && body.includes("this.agents.set(agentId,") &&
    source.includes("!conversation?.agent_free && !this.loadAgentRecord(agentId)") &&
    source.includes("listAgentMessages(agentId, body) {\n    if (this.strictAgentAccess && !this.loadAgentRecord(agentId))");
}

function agentLazyload(state) {
  if (hasNativeAgentLoading(state.patched)) return;
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // All three land together: lazy loading alone fixes nothing while the read paths
  // still test the map directly, and the read paths alone would never find the agent.
  {
    const refreshCount = countOccurrences(patched, AGENT_LAZYLOAD_REFRESH_TOKEN);
    const listConversationCount = countOccurrences(patched, AGENT_LAZYLOAD_LIST_CONVERSATION_TOKEN);
    const listAgentCount = countOccurrences(patched, AGENT_LAZYLOAD_LIST_AGENT_TOKEN);
    if ([refreshCount, listConversationCount, listAgentCount].every((count) => count === 1)) {
      patched = patched.replace(AGENT_LAZYLOAD_REFRESH_TOKEN, AGENT_LAZYLOAD_REFRESH_REPLACEMENT);
      patched = patched.replace(AGENT_LAZYLOAD_LIST_CONVERSATION_TOKEN, AGENT_LAZYLOAD_LIST_CONVERSATION_REPLACEMENT);
      patched = patched.replace(AGENT_LAZYLOAD_LIST_AGENT_TOKEN, AGENT_LAZYLOAD_LIST_AGENT_REPLACEMENT);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: lcp-agent-lazyload anchors matched refresh=${refreshCount} ` +
        `listConversation=${listConversationCount} listAgent=${listAgentCount}, expected exactly 1 each, ` +
        `in ${path} — skipping atomically; agents created after App Server start stay unreadable\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

// 0.34.39 binds the parse callback's argument as id2, 0.34.70 as id; the anchor is otherwise identical.
const CONVERSATION_LIST_MTIME_CALLBACK = "(id2) => this.executionAgentIdForConversation(id2)";
const CONVERSATION_LIST_MTIME_VARIANTS = ["id2", "id"].map((binding) => {
  const callback = `(${binding}) => this.executionAgentIdForConversation(${binding})`;
  return {
    token: CONVERSATION_LIST_MTIME_TOKEN.replaceAll(CONVERSATION_LIST_MTIME_CALLBACK, callback),
    replacement: CONVERSATION_LIST_MTIME_REPLACEMENT.replaceAll(CONVERSATION_LIST_MTIME_CALLBACK, callback),
  };
});

function currentConversationBindings(source) {
  return source.replaceAll("readFileSync9", "readFileSync26").replaceAll("join22", "join81")
    .replaceAll("statSync5", "statSync14").replaceAll("existsSync15", "existsSync32")
    .replaceAll("readdirSync3", "readdirSync13").replace(/\bentries\b/g, "entries2")
    .replace(/        this\.evictResidentHeadMessages\(key,[\s\S]+?this\.unreadTranscriptHeadBytesByKey\.delete\(key\);/, "        this.releaseResidentWindow(key);")
    .replace(/\bkey\b/g, "key3");
}
CONVERSATION_LIST_MTIME_VARIANTS.push(mapSite(CONVERSATION_LIST_MTIME_VARIANTS[1], currentConversationBindings));

CONVERSATION_LIST_MTIME_VARIANTS.push(mapSite(CONVERSATION_LIST_MTIME_VARIANTS.at(-1), source => source
  .replaceAll("readFileSync26", "readFileSync24").replaceAll("join81", "join88")
  .replaceAll("statSync14", "statSync13").replaceAll("existsSync32", "existsSync30")
  .replaceAll("readdirSync13", "readdirSync10")));

function conversationListMtime(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  {
    const counts = CONVERSATION_LIST_MTIME_VARIANTS.map(({ token }) => countOccurrences(patched, token));
    const occurrences = counts.reduce((sum, count) => sum + count, 0);
    const variant = CONVERSATION_LIST_MTIME_VARIANTS[counts.indexOf(1)];
    if (occurrences === 1 && variant) {
      patched = patched.replace(variant.token, () => variant.replacement);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: lcp-conversation-list-mtime anchor matched ${occurrences} time(s), expected exactly 1, ` +
        `in ${path} — running without it; every conversation list re-reads every conversation.json\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function simplePatch({ token, replacement, replaceAll, helper, warning }) {
  return (state) => {
    if (!state.patched.includes(token)) {
      state.skippedPatches += 1;
      if (state.warn) process.stderr.write(warning(state.path));
      return;
    }
    state.patched = replaceAll
      ? state.patched.replaceAll(token, replacement)
      : state.patched.replace(token, replacement);
    state.appliedPatches += 1;
    if (helper) state.patched = injectHelperAfterShebang(state.patched, helper);
  };
}

const settle = simplePatch({
  token: SETTLE_BUG_LITERAL, replacement: SETTLE_FIX_LITERAL,
  replaceAll: false, helper: null,
  warning: (path) => `[letta-code-patch] WARN: settle-bug literal not found in ${path} — ` +
      `running unpatched (letta-code likely upgraded past 0.26.1)\n`,
});
const thinkingSettings = simplePatch({
  token: THINKING_SETTINGS_BUG_LITERAL, replacement: THINKING_SETTINGS_FIX_LITERAL,
  replaceAll: true, helper: null,
  warning: (path) => `[letta-code-patch] WARN: thinking-settings literal not found in ${path} — ` +
      `running without lcp-9pn settings guard\n`,
});
function thinkingRequest(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  {
    const guard = matchOnce(patched, THINKING_REQUEST_GUARD_PATTERN);
    if (guard) {
      patched = patched.replace(guard[0], thinkingRequestGuardInsert(guard[1] ?? "options"));
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: thinking-request guard anchor did not match exactly once in ${path} — ` +
        `running without lcp-9pn request guard\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function thinkingChokepoint(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-7kk: universal chokepoint normalizer for every Anthropic request.
  let appliedThinkingChokepoint = false;
  if (patched.includes(THINKING_CHOKEPOINT_TOKEN)) {
    patched = patched.replaceAll(THINKING_CHOKEPOINT_TOKEN, THINKING_CHOKEPOINT_REPLACEMENT);
    appliedPatches += 1;
    appliedThinkingChokepoint = true;
  }
  if (patched.includes(THINKING_STREAM_CHOKEPOINT_TOKEN)) {
    patched = patched.replaceAll(THINKING_STREAM_CHOKEPOINT_TOKEN, THINKING_STREAM_CHOKEPOINT_REPLACEMENT);
    appliedPatches += 1;
    appliedThinkingChokepoint = true;
  }
  if (appliedThinkingChokepoint) {
    patched = injectHelperAfterShebang(patched, THINKING_HELPER_DEFINITION);
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: thinking chokepoint token not found in ${path} — ` +
      `running without lcp-7kk request normalizer\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function modelSettings(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  let appliedModelSettingsGuard = false;
  if (patched.includes(MODEL_SETTINGS_RETURN_TOKEN)) {
    patched = patched.replaceAll(MODEL_SETTINGS_RETURN_TOKEN, MODEL_SETTINGS_RETURN_REPLACEMENT);
    appliedPatches += 1;
    appliedModelSettingsGuard = true;
  }
  if (patched.includes(EFFECTIVE_AGENT_SETTINGS_TOKEN)) {
    patched = patched.replaceAll(EFFECTIVE_AGENT_SETTINGS_TOKEN, EFFECTIVE_AGENT_SETTINGS_REPLACEMENT);
    appliedPatches += 1;
    appliedModelSettingsGuard = true;
  }
  if (appliedModelSettingsGuard) {
    patched = injectHelperAfterShebang(patched, MODEL_SETTINGS_HELPER_DEFINITION);
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: model_settings thinking guard token not found in ${path} — ` +
      `running without lcp-0u15 settings normalizer\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function localVisionInput(state) {
  const variant = uniqueVariant(state.patched, LOCAL_VISION_INPUT_VARIANTS);
  if (!variant) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: local vision input token not found exactly once in ${state.path} — ` +
      `Read(image) may still be placeholdered by model.input gates\n`,
    );
    return;
  }
  state.patched = state.patched.replace(variant.token, variant.replacement);
  state.appliedPatches += 1;
  state.patched = injectHelperAfterShebang(state.patched, LOCAL_VISION_INPUT_HELPER_DEFINITION);
}
function visionGate(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-qi2f: inbound user-image gate at the request-build site.
  const variant = uniqueVariant(patched, VISION_GATE_VARIANTS);
  if (variant) {
    patched = patched.replace(variant.token, () => variant.replacement);
    appliedPatches += 1;
    // Ensure the helper is present even if the input-construction token above
    // was absent (idempotent: the helper uses `|| function` guard).
    patched = injectHelperAfterShebang(patched, LOCAL_VISION_INPUT_HELPER_DEFINITION);
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: vision gate token (toChatMessages supportsImages) not found exactly once in ${path} — ` +
      `inbound user images may still be omitted\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function downgradeImages(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-qi2f: downgradeUnsupportedImages — the real inbound user-image strip.
  const variant = uniqueVariant(patched, DOWNGRADE_IMAGES_VARIANTS);
  if (variant) {
    patched = patched.replace(variant.token, () => variant.replacement);
    appliedPatches += 1;
    patched = injectHelperAfterShebang(patched, LOCAL_VISION_INPUT_HELPER_DEFINITION);
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: downgradeUnsupportedImages token not found exactly once in ${path} — ` +
      `inbound user images may still be omitted\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function multimodalToolReturn(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  const multimodalVariant = MULTIMODAL_TOOL_RETURN_VARIANTS.find((variant) => patched.includes(variant.token));
  if (multimodalVariant) {
    patched = patched.replace(multimodalVariant.token, multimodalVariant.replacement);
    appliedPatches += 1;
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: multimodal tool-return token not found in ${path} — ` +
      `Read(image) may still be reduced to display text before storage\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function toolReturnContent(state) {
  const variant = uniqueVariant(state.patched, TOOL_RETURN_CONTENT_VARIANTS);
  if (!variant) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: tool-return content coercion token not found exactly once in ${state.path} — ` +
      `Read(image) approval turns may still be normalized to text only\n`,
    );
    return;
  }
  state.patched = state.patched.replace(variant.token, variant.replacement);
  state.appliedPatches += 1;
  state.patched = injectHelperAfterShebang(state.patched, TOOL_RETURN_CONTENT_HELPER_DEFINITION);
}
function patchToolsetCatalog(patched) {
  let appliedCount = 0;
  // letta-code >= 0.32.17 toolset catalog (see TOOLSET_CATALOG_*_TOKEN).
  /** @type {Array<[string, string]>} */
  const toolsetCatalogVariants = [
    [TOOLSET_CATALOG_DEFAULT_TOKEN, TOOLSET_CATALOG_DEFAULT_REPLACEMENT],
    [TOOLSET_CATALOG_CODEX_TOKEN, TOOLSET_CATALOG_CODEX_REPLACEMENT],
    [TOOLSET_CATALOG_LETTA_TOKEN, TOOLSET_CATALOG_LETTA_REPLACEMENT],
  ];
  for (const [token, replacement] of toolsetCatalogVariants) {
    if (countOccurrences(patched, token) === 1) {
      patched = patched.replace(token, replacement);
      appliedCount += 1;
    }
  }
  return { patched, appliedCount };
}

function generateImageTool(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  let appliedGenerateImageTool = false;
  if (patched.includes(TOOL_DEFINITIONS_ASSIGN_TOKEN)) {
    patched = patched.replace(TOOL_DEFINITIONS_ASSIGN_TOKEN, TOOL_DEFINITIONS_ASSIGN_REPLACEMENT);
    appliedPatches += 1;
    appliedGenerateImageTool = true;
  }
  if (patched.includes(DEFAULT_TOOLS_TOKEN)) {
    patched = patched.replaceAll(DEFAULT_TOOLS_TOKEN, DEFAULT_TOOLS_REPLACEMENT);
    appliedPatches += 1;
    appliedGenerateImageTool = true;
  }
  if (patched.includes(DEFAULT_TOOLS_INDENTED_TOKEN)) {
    patched = patched.replaceAll(DEFAULT_TOOLS_INDENTED_TOKEN, DEFAULT_TOOLS_INDENTED_REPLACEMENT);
    appliedPatches += 1;
    appliedGenerateImageTool = true;
  }
  if (patched.includes(OPENAI_TOOLS_TOKEN)) {
    patched = patched.replaceAll(OPENAI_TOOLS_TOKEN, OPENAI_TOOLS_REPLACEMENT);
    appliedPatches += 1;
    appliedGenerateImageTool = true;
  }
  if (patched.includes(OPENAI_TOOLS_INDENTED_TOKEN)) {
    patched = patched.replaceAll(OPENAI_TOOLS_INDENTED_TOKEN, OPENAI_TOOLS_INDENTED_REPLACEMENT);
    appliedPatches += 1;
    appliedGenerateImageTool = true;
  }
  const catalog = patchToolsetCatalog(patched);
  patched = catalog.patched;
  appliedPatches += catalog.appliedCount;
  if (catalog.appliedCount) appliedGenerateImageTool = true;
  if (appliedGenerateImageTool) {
    patched = injectHelperAfterShebang(patched, GENERATE_IMAGE_TOOL_HELPER_DEFINITION);
  } else {
    skippedPatches += 1;
    if (warn) process.stderr.write(
      `[letta-code-patch] WARN: generate_image tool registry tokens not found in ${path} — ` +
      `native image generation tool will not be registered\n`,
    );
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function systemPrompt(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-aioi8-p1 (patch #18): dirty-check system-prompt.json writes.
  // FAIL-OPEN with a unique-match assertion: anchor absent OR matched more
  // than once → warn + skip, never throw at boot.
  {
    const persist = matchOnce(patched, isRelease145(patched) ? SYS_PROMPT_ATOMIC_PATTERN : SYS_PROMPT_PERSIST_PATTERN);
    if (persist) {
      const [token, key, join, mkdirSync, writeFileSync] = persist;
      patched = patched.replace(
        token,
        sysPromptPersistReplacement(key ?? "", join ?? "", mkdirSync ?? "", writeFileSync ?? ""),
      );
      patched = injectHelperAfterShebang(patched, SYS_PROMPT_MEMO_HELPER_DEFINITION);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: persistCompiledSystemPrompt anchor did not match exactly once in ${path} — ` +
        `running without lcp-aioi8-p1 dirty-check (every append rewrites system-prompt.json)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function cloneMap(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-aioi8-p2 (patch #19): dehydrate the persisted-message dedupe map.
  // ATOMIC: all three anchors must each match exactly once or NONE are
  // applied — a partial apply would mix clone-objects and JSON strings in the
  // same map and break the duplicate-append guard. FAIL-OPEN on any mismatch.
  {
    /** @type {Array<[string, string]>} */
    const bulkVariants = [
      [CLONE_MAP_BULK_TOKEN, CLONE_MAP_BULK_REPLACEMENT],
      [CLONE_MAP_BULK_TOKEN_V2, CLONE_MAP_BULK_REPLACEMENT_V2],
      [renamedBulkBindings(CLONE_MAP_BULK_TOKEN_V2), renamedBulkBindings(CLONE_MAP_BULK_REPLACEMENT_V2)],
    ];
    const bulkOccurrences = bulkVariants.reduce((n, [token]) => n + countOccurrences(patched, token), 0);
    const bulkVariant = bulkVariants.find(([token]) => countOccurrences(patched, token) === 1);
    const appendOccurrences = countOccurrences(patched, CLONE_MAP_APPEND_TOKEN);
    const compareVariants = CLONE_MAP_COMPARE_VARIANTS.filter(([token]) => countOccurrences(patched, token) === 1);
    const compareOccurrences = CLONE_MAP_COMPARE_VARIANTS.reduce((n, [token]) => n + countOccurrences(patched, token), 0);
    if (bulkVariant && compareVariants.length === 1 && [bulkOccurrences, appendOccurrences, compareOccurrences].every((count) => count === 1)) {
      const [bulkToken, bulkReplacement] = bulkVariant;
      const [compareToken, compareReplacement] = compareVariants[0];
      patched = patched.replace(bulkToken, bulkReplacement);
      patched = patched.replace(CLONE_MAP_APPEND_TOKEN, CLONE_MAP_APPEND_REPLACEMENT);
      patched = patched.replace(compareToken, compareReplacement);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: clone-map anchors matched bulk=${bulkOccurrences} append=${appendOccurrences} compare=${compareOccurrences} ` +
        `(expected exactly 1 each) in ${path} — skipping all of lcp-aioi8-p2 atomically ` +
        `(persisted-message dedupe map keeps full structuredClone graphs)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function openaiApproval(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-oaiap: stop the OpenAI API from aborting auto-approved tool turns.
  {
    const occurrences = countOccurrences(patched, OPENAI_APPROVAL_BAIL_TOKEN);
    if (occurrences === 1) {
      patched = patched.replace(OPENAI_APPROVAL_BAIL_TOKEN, OPENAI_APPROVAL_BAIL_REPLACEMENT);
      patched = injectHelperAfterShebang(patched, OPENAI_APPROVAL_BAIL_HELPER);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: WAITING_ON_APPROVAL anchor matched ${occurrences} time(s), expected exactly 1, in ${path} — ` +
        `running without lcp-oaiap (the OpenAI API will keep replacing auto-approved tool answers ` +
        `with the canned "requires interactive approval" note)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function assistantOtid(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-otid: carry the streamed segment otid onto the durable assistant record,
  // so clients can pair the streamed row with the settled one by identity rather
  // than by matching their text. Both anchors must be unique and both must land,
  // or neither does: stamping without persisting is dead weight, and persisting
  // without stamping stores an otid that no stream ever emitted.
  {
    const stamp = OTID_STAMP_VARIANTS.find(
      (variant) => countOccurrences(patched, variant.token) === 1,
    );
    const stampOccurrences = stamp ? 1 : 0;
    const persistVariants = OTID_PERSIST_VARIANTS.filter((variant) => countOccurrences(patched, variant.token) === 1);
    const persistOccurrences = OTID_PERSIST_VARIANTS.reduce((n, variant) => n + countOccurrences(patched, variant.token), 0);
    const renamedProjection = (text) => text.replace(/\bmessage\b/g, "message2").replace("      date,", "      date: date9,");
    const projections = [
      [OTID_PROJECT_TOKEN, OTID_PROJECT_REPLACEMENT],
      [renamedProjection(OTID_PROJECT_TOKEN), renamedProjection(OTID_PROJECT_REPLACEMENT)],
    ];
    const projectOccurrences = projections.reduce((n, [token]) => n + countOccurrences(patched, token), 0);
    const project = projections.find(([token]) => patched.includes(token));
    if (stamp && project && persistVariants.length === 1 && [persistOccurrences, projectOccurrences].every((count) => count === 1)) {
      patched = patched.replace(stamp.token, stamp.replacement);
      patched = patched.replace(persistVariants[0].token, persistVariants[0].replacement);
      patched = patched.replace(project[0], project[1]);
      patched = injectHelperAfterShebang(patched, OTID_HELPER);
      patched = injectHelperAfterShebang(patched, OTID_PROJECT_HELPER);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: assistant-otid anchors matched stamp=${stampOccurrences} persist=${persistOccurrences} project=${projectOccurrences} ` +
        `(expected exactly 1 each) in ${path} — skipping lcp-otid atomically ` +
        `(stored assistant messages keep no stream identity, so clients fall back to content matching)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function conversationLastRun(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-clr: conversation-scoped lastRunAt for the agent-info reminder.
  // Unique-match assertion (skip on miss or duplicate rather than patching
  // the wrong site): the listen path is the only place that builds
  // `listenAgentMetadata` from `cachedAgent.last_run_completion`, but a
  // future version could clone that block for the warmup path — in which
  // case the patch must skip and leave that copy alone.
  {
    const occurrences = countOccurrences(patched, CONVERSATION_LAST_RUN_TOKEN);
    if (occurrences === 1) {
      patched = patched.replace(CONVERSATION_LAST_RUN_TOKEN, CONVERSATION_LAST_RUN_REPLACEMENT);
      patched = injectHelperAfterShebang(patched, CONVERSATION_LAST_RUN_HELPER_DEFINITION);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: conversation-last-run token matched ${occurrences} time(s), expected exactly 1, in ${path} — ` +
        `running without lcp-clr (the agent-info reminder will continue to report the agent's ` +
        `default-conversation timestamp in non-default conversations)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function buildAgentInfo(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-clr-x: rewrite buildAgentInfo to dispatch on the structured object
  // returned by the lcp-clr helper. Fail-open on count != 1 — never patch
  // the wrong site or break the reminder builder. The two patches are
  // independent: if lcp-clr-x lands but lcp-clr didn't (anchor drifted),
  // the renderer still works against the legacy string-shaped lastRunAt
  // because the normalization branch treats strings as kind:"this".
  {
    const occurrences = countOccurrences(patched, BUILD_AGENT_INFO_TOKEN);
    if (occurrences === 1) {
      patched = patched.replace(BUILD_AGENT_INFO_TOKEN, BUILD_AGENT_INFO_REPLACEMENT);
      patched = injectHelperAfterShebang(patched, BUILD_AGENT_INFO_HELPER_DEFINITION);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: buildAgentInfo token matched ${occurrences} time(s), expected exactly 1, in ${path} — ` +
        `running without lcp-clr-x (cross-conversation fallback won't render; "No previous messages" ` +
        `and the agent-level timestamp keep showing as before)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function reflectionControls(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-reflection-controls: Keep command wire shape, per-agent persistence,
  // and launch behavior coherent. A partial patch would advertise settings that
  // are dropped by persistence or a model that never reaches the subagent, so
  // every exact anchor must match once before any rewrite is made.
  {
    const countsByVariant = REFLECTION_CONTROLS_VARIANTS.map((patches) => patches.map(({ token }) => countOccurrences(patched, token)));
    const matching = REFLECTION_CONTROLS_VARIANTS.filter((_, index) => countsByVariant[index].every((count) => count === 1));
    const counts = countsByVariant.map((variantCounts) => variantCounts.join(",")).join(" | ");
    if (matching.length === 1) {
      for (const { token, replacement } of matching[0]) {
        patched = patched.replace(token, () => replacement);
      }
      patched = injectHelperAfterShebang(patched, REFLECTION_CONTROLS_HELPER);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: lcp-reflection-controls anchors matched ${counts} (expected 1 each in exactly one binding variant) in ${path} — ` +
        `running without per-agent reflection model/focus/outcomes\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function modelCatalog(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-model-catalog: unique anchors, atomic update, fail open on drift.
  {
    const counts = MODEL_CATALOG_PATCHES.map(({ token }) => countOccurrences(patched, token));
    if (counts.every((count) => count === 1)) {
      for (const { token, addition } of MODEL_CATALOG_PATCHES) {
        patched = patched.replace(token, token + addition);
      }
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: lcp-model-catalog anchors matched ${counts.join(",")} (expected 1 each) in ${path} — ` +
        `running with the bundled native model catalog\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function contextCap(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-ctxcap: lmStudioDiscover clamps every discovered model's context window
  // to LOCAL_ENDPOINT_DEFAULT_CONTEXT_WINDOW (128k) even when the endpoint
  // (our LiteLLM adapter) advertises more, so 1M-context models show as 128k in
  // clients. Keep the default as the fallback for unknown models but trust an
  // advertised value. Unique-match assertion; fail-open to the stock clamp.
  {
    const length = isRelease145(patched) ? "contextLength" : "metadata.contextLength";
    const token = `Math.min(${length} ?? LOCAL_ENDPOINT_DEFAULT_CONTEXT_WINDOW, LOCAL_ENDPOINT_DEFAULT_CONTEXT_WINDOW)`;
    const occurrences = countOccurrences(patched, token);
    if (occurrences === 1) {
      patched = patched.replace(token, `(${length} ?? LOCAL_ENDPOINT_DEFAULT_CONTEXT_WINDOW)`);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: local-endpoint context clamp matched ${occurrences} time(s), expected exactly 1, in ${path} — ` +
        `running without lcp-ctxcap (local-endpoint models stay capped at 128k)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function reflectionHide(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-reflhide: reflection integration runs as the PARENT agent (existingAgentId) in a fresh
  // conversation that it only titles, so every integration landed in the parent's conversation
  // list (126 on PM-letta-mobile by 2026-10-22; letta-code archives one only when the integration
  // succeeds). Mark it hidden wherever it is titled: listLocalConversations drops hidden rows and
  // the conversation stays retrievable by id. Expect both title sites (on start, and the archive
  // on success); fail-open to stock when the count differs.
  {
    const token = "summary: buildReflectionIntegrationConversationTitle(";
    const occurrences = countOccurrences(patched, token);
    if (occurrences === 2) {
      patched = patched.split(token).join("hidden: true, " + token);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: reflection integration title matched ${occurrences} time(s), expected exactly 2, in ${path} — ` +
        `running without lcp-reflhide (reflection integration conversations stay listed)\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

function subagentErrorLog(state) {
  let { patched, appliedPatches, skippedPatches } = state;
  const { path, warn } = state;

  // lcp-subagent-errlog: a subagent runs as a child `letta -p` process and letta-code reports its
  // failures only through debugWarn, which writes nothing unless debug logging is on, so a failed
  // reflection integration left no trace anywhere (letta-mobile-vmwl1). Also write subagent
  // warnings, and each failed exit with the child's stderr tail, to stderr, which the App Server
  // log captures. Two unique-match sites, applied together; fail-open to stock otherwise.
  {
    const warnToken = "function debugWarn(prefix, message, ...args) {\n";
    const warnReplacement = warnToken +
      "  if (prefix === \"subagent\") process.stderr.write(`[lcp-subagent] WARN: ${message}\\n`);\n";
    const exitToken = "function describeSubagentExit(exitCode, exitSignal, stderr) {\n";
    const exitReplacement = exitToken +
      "  process.stderr.write(`[lcp-subagent] exit code=${exitCode} signal=${exitSignal} stderr tail: ` +\n" +
      "    `${String(stderr ?? \"\").trim().slice(-2000).replace(/\\s*\\n\\s*/g, \" ⏎ \")}\\n`);\n";
    const warnCount = countOccurrences(patched, warnToken);
    const exitCount = countOccurrences(patched, exitToken);
    if (warnCount === 1 && exitCount === 1) {
      patched = patched.replace(warnToken, warnReplacement).replace(exitToken, exitReplacement);
      appliedPatches += 1;
    } else {
      skippedPatches += 1;
      if (warn) process.stderr.write(
        `[letta-code-patch] WARN: subagent error sites matched debugWarn=${warnCount} describeSubagentExit=${exitCount}, ` +
        `expected 1 each, in ${path} — running without lcp-subagent-errlog\n`,
      );
    }
  }

  Object.assign(state, { patched, appliedPatches, skippedPatches });
}

// lcp-agent-task-status (letta-mobile-mdhuf): publish every running-state
// transition together, or leave the bundle untouched if any anchor drifts.
// One site list per release shape. 0.34.70 renamed the catch binding (errorMessage5 ->
// errorMessage6) and added two failure transitions to the task stop path (a confirmed remote
// stop that timed out, and a stopped conversation); both must notify like the others.
const AGENT_TASK_STATUS_COMMON = [
  ['  backgroundTasks.set(taskId, bgTask);\n  registerSubagentAbortHook(subagentId, buildBackgroundTaskAbortHook(taskId, abortController));', 'bgTask'],
  ['    bgTask.status = result3.success ? "completed" : "failed";\n    if (result3.error) {', 'bgTask'],
];
const AGENT_TASK_STATUS_STOP = ['      task.status = "failed";\n      scheduleBackgroundTaskCleanup(task_id);', 'task'];
const AGENT_TASK_STATUS_VARIANTS = [
  [...AGENT_TASK_STATUS_COMMON, ['    bgTask.status = "failed";\n    bgTask.error = errorMessage5;', 'bgTask'], AGENT_TASK_STATUS_STOP],
  [
    ...AGENT_TASK_STATUS_COMMON,
    ['    bgTask.status = "failed";\n    bgTask.error = errorMessage6;', 'bgTask'],
    ['          task.status = "failed";\n          scheduleBackgroundTaskCleanup(task_id);\n          return {', 'task'],
    ['          task.status = "failed";\n          scheduleBackgroundTaskCleanup(task_id);\n          task.cancelPendingWakes', 'task'],
    AGENT_TASK_STATUS_STOP,
  ],
  // 0.34.98 settles through the lifecycle and replaces result3/errorMessage6.
  [
    ['  backgroundTasks.set(taskId, bgTask);\n  registerSubagentAbortHook(subagentId, buildBackgroundTaskAbortHook(taskId, abortController));', 'bgTask'],
    ['    bgTask.status = terminal.status === "stopped" ? "failed" : terminal.status;\n    if (outcome.error) {', 'bgTask'],
    ['          task.status = "failed";\n          markStopped();\n          scheduleBackgroundTaskCleanup(task_id);\n          return {', 'task'],
    ['          task.status = "failed";\n          scheduleBackgroundTaskCleanup(task_id);\n          markStopped();\n          task.cancelPendingWakes', 'task'],
    ['      task.status = "failed";\n      scheduleBackgroundTaskCleanup(task_id);\n      markStopped();', 'task'],
  ],
];
function agentTaskStatus(state) {
  const token = "// lcp-agent-task-status";
  if (state.patched.includes(token)) return;
  const matching = AGENT_TASK_STATUS_VARIANTS.filter((variant) =>
    variant.every(([anchor]) => countOccurrences(state.patched, anchor) === 1));
  // Exactly one release shape, or none: an ambiguous bundle is drift too.
  const sites = matching.length === 1 ? matching[0] : null;
  if (!sites) {
    const counts = AGENT_TASK_STATUS_VARIANTS.map((variant) => variant.map(([anchor]) => countOccurrences(state.patched, anchor)).join(","));
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: lcp-agent-task-status anchors matched ${counts.join(" | ")} (expected 1 each in exactly one release variant; ${matching.length} matched) in ${state.path} — running without agent task status notifications\n`,
    );
    return;
  }
  for (const [anchor, task] of sites) {
    const newline = anchor.indexOf("\n");
    const indent = anchor.match(/^ */)[0];
    const replacement = anchor.slice(0, newline) + `\n${indent}notifyBackgroundProcessStateChanged(${task}.runtimeScope); ${token}` + anchor.slice(newline);
    state.patched = state.patched.replace(anchor, replacement);
  }
  state.appliedPatches += 1;
}

// Host-neutral agent store. Agent state replicates between nodes in both directions, so the
// bytes the local store writes must mean the same thing on every machine: no counters that
// two nodes advance independently, no CRLF that depends on the writer's OS, and no absolute
// host paths. Each patch below is one counted lcp id, matches its anchors exactly once and
// fails open on drift like every other patch in this file.

// lcp-conversation-uuid: nextConversationId() minted `local-conv-<N>` from a backend-wide
// counter (the max numeric suffix over every loaded conversation), so two nodes mint the same
// id for different conversations. `randomUUID8` is node:crypto's randomUUID, imported at module
// scope, and createEphemeralConversation already mints `local-conv-<uuid>`. The loop still
// skips an id whose record or directory exists. conversationSeq becomes dead: numericSuffix()
// of a uuid suffix only ever feeds that counter.
const CONVERSATION_UUID_TOKEN =
  "      this.conversationSeq += 1;\n" +
  "      const conversationId = `${this.conversationIdPrefix}${this.conversationSeq}`;";
const CONVERSATION_UUID_REPLACEMENT =
  "      const conversationId = `${this.conversationIdPrefix}${randomUUID8()}`; // lcp-conversation-uuid";

// lcp-ui-msg-uuid: nextLocalMessageId() minted `ui-msg-<N>` from a counter rebuilt only from
// loaded in_context ids, so after compaction (or on another node) it can reuse an id already in
// the conversation's history. Readers checked against 0.34.39:
//  - LocalStore pagination finds before/after cursors by id equality, not by order;
//  - numericSuffix() only feeds localMessageSeq, now dead;
//  - numericId()'s /ui-msg-(\d+)$/ (migrateLocalBackendTranscripts) only seeds the counter for
//    ids it mints while converting pre-pi legacy transcripts. A uuid suffix never matches it
//    (hyphens), so it reads 0 and the numeric ids it mints cannot collide with uuid ids;
//  - App Server clients key on the `ui-msg-` prefix only.
const UI_MSG_UUID_TOKEN =
  "    this.localMessageSeq += 1;\n" +
  "    return `${this.localMessageIdPrefix}${this.localMessageSeq}`;";
const UI_MSG_UUID_REPLACEMENT =
  "    return `${this.localMessageIdPrefix}${randomUUID8()}`; // lcp-ui-msg-uuid";

// lcp-memory-lf: when the memory repo already has attributes, Git's "input" fallback
// normalizes newly added text only where attributes leave the choice to core.autocrlf.
// Leave local choices alone and never stage someone else's attributes or renormalize history.
// Repos without attributes get the shared LF rule through the init or a dedicated commit.
const MEMORY_LF_PREPARE_HEAD_TOKEN = "async function prepareLocalOnlyMemoryRepoForGitOps(memoryDir, author) {\n";
const MEMORY_LF_PREPARE_TAIL_TOKEN =
  '  if (await getLocalGitConfig(memoryDir, "commit.gpgsign") === null) {\n' +
  '    await setLocalGitConfig(memoryDir, "commit.gpgsign", "false");\n' +
  "  }\n" +
  "}";
const MEMORY_LF_PREPARE_TAIL_REPLACEMENT =
  '  if (await getLocalGitConfig(memoryDir, "commit.gpgsign") === null) {\n' +
  '    await setLocalGitConfig(memoryDir, "commit.gpgsign", "false");\n' +
  "  }\n" +
  "  await __lcpEnsureMemoryLineEndings(memoryDir, author);\n" +
  "}";
// The fs and path bindings carry minifier suffixes; capture them from initializeLocalMemoryRepo,
// which lives in the same module, instead of hard-coding them.
const MEMORY_LF_INIT_FS_PATTERN =
  /if \(!(existsSync\d*)\((join\d*)\(params\.memoryDir, "\.git"\)\)\) \{\n {4}await runGit\(params\.memoryDir, \["init"\]\);/g;
const MEMORY_LF_INIT_COMMIT_PATTERN =
  /(writeFileSync\d*)\(fullPath, file\.content, "utf8"\);\n {4}pathspecs\.push\(relativePath\);\n {2}\}\n {2}await prepareLocalOnlyMemoryRepoForGitOps\(params\.memoryDir, author\);\n {2}if \(pathspecs\.length > 0\) \{/g;

function memoryLfHelper(existsSync, join, writeFileSync) {
  return (
    "// lcp-memory-lf: LF line endings for the memory repo, on every host.\n" +
    "async function __lcpHasCommittedAttributes(memoryDir) {\n" +
    "  try {\n" +
    '    await runGit(memoryDir, ["cat-file", "-e", "HEAD:.gitattributes"]);\n' +
    "    return true;\n" +
    "  } catch { return false; }\n" +
    "}\n" +
    "async function __lcpEnsureMemoryLineEndings(memoryDir, author) {\n" +
    "  const converged = globalThis.__lcpMemoryLineEndingsConverged ??= new Set;\n" +
    "  if (converged.has(memoryDir)) return;\n" +
    "  try {\n" +
    `    const attributesPath = ${join}(memoryDir, ".gitattributes");\n` +
    '    const autocrlf = await getLocalGitConfig(memoryDir, "core.autocrlf");\n' +
    `    if (${existsSync}(attributesPath)) {\n` +
    '      if (autocrlf === null) await setLocalGitConfig(memoryDir, "core.autocrlf", "input");\n' +
    "    } else {\n" +
    "      const hasHead = await hasMemoryHead(memoryDir);\n" +
    "      if (hasHead && await __lcpHasCommittedAttributes(memoryDir)) return;\n" +
    '      if (autocrlf !== "false") await setLocalGitConfig(memoryDir, "core.autocrlf", "false");\n' +
    `      ${writeFileSync}(attributesPath, "* text=auto eol=lf\\n", { flag: "wx" });\n` +
    "      if (!hasHead) return;\n" +
    '      await commitMemoryPaths(memoryDir, [".gitattributes"], "chore: normalize memory line endings to LF", author);\n' +
    "    }\n" +
    "    converged.add(memoryDir);\n" +
    "  } catch (error4) {\n" +
    '    process.stderr.write("[lcp-memory-lf] WARN: could not normalize memory line endings\\n");\n' +
    '    debugWarn("memfs-git", `lcp-memory-lf: could not normalize line endings in ${memoryDir}: ${error4 instanceof Error ? error4.message : String(error4)}`);\n' +
    "  }\n" +
    "}\n"
  );
}

// lcp-session-cwd: the messages.jsonl session line recorded the App Server's process.cwd(), an
// absolute host path. Both writers (the LocalStore header and the transcript migration) now
// record LETTA_WORKSPACE_ID when the node sets it and omit the field otherwise. No letta-code
// reader needs it: the only `row.cwd` readers parse other tools' transcripts, and they treat
// it as optional.
const SESSION_CWD_SITES = [
  {
    token:
      "    timestamp: conversation.created_at ?? currentIsoTimestamp(),\n" +
      "    cwd: process.cwd()\n" +
      "  };",
    replacement:
      "    timestamp: conversation.created_at ?? currentIsoTimestamp(),\n" +
      "    ...process.env.LETTA_WORKSPACE_ID ? { cwd: process.env.LETTA_WORKSPACE_ID } : {} // lcp-session-cwd\n" +
      "  };",
  },
  {
    token:
      "      timestamp: input.createdAt ?? new Date().toISOString(),\n" +
      "      cwd: process.cwd()\n" +
      "    },",
    replacement:
      "      timestamp: input.createdAt ?? new Date().toISOString(),\n" +
      "      ...process.env.LETTA_WORKSPACE_ID ? { cwd: process.env.LETTA_WORKSPACE_ID } : {} // lcp-session-cwd\n" +
      "    },",
  },
];

// lcp-agent-description: the default description embedded the creating process's cwd, which
// is persisted in the agent record and echoed in every agent-info reminder.
const AGENT_DESCRIPTION_TOKEN = "options.description ?? `Letta Code agent created in ${process.cwd()}`;";
const AGENT_DESCRIPTION_REPLACEMENT = 'options.description ?? "Letta Code agent"; // lcp-agent-description';

// lcp-memory-dir-token: the agent-info reminder, persisted verbatim in messages.jsonl, printed
// this node's absolute memory root. Emit the literal $MEMORY_DIR, which every node sets for
// tools and which the memory projections already use. This anchor sits after the region
// lcp-clr-x rewrites and does not overlap it.
const MEMORY_DIR_TOKEN =
  "- **Memory directory (also stored in \\`MEMORY_DIR\\` env var)**: \\`${getScopedMemoryFilesystemRoot(agentInfo.id)}\\``";
const MEMORY_DIR_REPLACEMENT =
  "- **Memory directory (also stored in \\`MEMORY_DIR\\` env var)**: \\`$MEMORY_DIR\\``";

// lcp-model-profile: replicated agent and conversation records store a model profile handle
// (`profile/<id>`), never a provider handle. resolvePiModelForAgent is the one turn-time site
// where a stored handle becomes a provider, model and auth (turns, context preflight,
// compaction and summaries all call it), so the node's binding is applied here and nothing is
// written back. The binding comes from globalThis.__lcpResolveModelProfile, which the node-local
// profile-provider mod installs (mods/profile-provider.mjs). A profile handle with no resolver,
// or one the resolver does not bind, throws: it never falls through to another provider.
const MODEL_PROFILE_PREFIX = "profile/";
// The user's context cap on a profile-bound conversation. `/context-limit` (alias
// `/set-max-context`, applySetMaxContext) stores the cap in context_window_limit, the field every
// model switch also fills with the catalog default, and the profile resolver drops that field
// because it cannot tell the two apart. So the cap is also recorded in its own field, in the
// conversation record (or the agent record for the default conversation), which replicates with
// the record. It is only valid while the stock field still holds it: a later write that stores a
// different window there (a model switch to another default, a reset) removes it, so a user cap
// is lost exactly when it is lost today, and the reader ignores it when the two differ (a node
// without this patch keeps unknown conversation fields while it rewrites context_window_limit). On a profile turn the field rides in the turn's settings
// from the same layer the stock cap comes from, the resolver gets it as its third argument, and
// the effective window is the smallest of it, the binding's context_window_limit and the bound
// model's own window. Without a user cap nothing changes. Local backend only.
const USER_CAP_FIELD = "lcp_user_context_window_limit";
const USER_CAP_MARKER = "// lcp-profile-user-cap";
const USER_CAP_EFFECTIVE_TOKEN =
  "function effectiveAgentForConversation(agent, conversation) {\n" +
  "  const conversationRecord = conversation;\n";
const USER_CAP_EFFECTIVE_REPLACEMENT =
  `function effectiveAgentForConversation(agent, conversation) { ${USER_CAP_MARKER}: a profile turn carries the user's cap.\n` +
  "  const effective = __lcpStockEffectiveAgentForConversation(agent, conversation);\n" +
  `  if (typeof effective.model !== "string" || !effective.model.startsWith(${JSON.stringify(MODEL_PROFILE_PREFIX)})) return effective;\n` +
  "  const conversationRecord = isRecord2(conversation) ? conversation : {};\n" +
  '  const fromConversation = typeof conversationRecord.context_window_limit === "number";\n' +
  '  const conversationDefault = isRecord2(conversationRecord.model_settings) && typeof conversationRecord.model_settings.context_window_limit === "number";\n' +
  `  const userCap = fromConversation ? conversationRecord.${USER_CAP_FIELD} : conversationDefault ? undefined : agent?.${USER_CAP_FIELD};\n` +
  "  const storedCap = fromConversation ? conversationRecord.context_window_limit : agent?.model_settings?.context_window_limit;\n" +
  '  if (typeof userCap !== "number" || userCap !== storedCap) return effective;\n' +
  `  return { ...effective, model_settings: { ...effective.model_settings, ${USER_CAP_FIELD}: userCap } };\n` +
  "}\n" +
  "function __lcpStockEffectiveAgentForConversation(agent, conversation) {\n" +
  "  const conversationRecord = conversation;\n";
const USER_CAP_CLAMP_TOKEN =
  "  const contextWindow = configuredContextWindow && isLocalOllama ? Math.min(configuredContextWindow, hookedModel.contextWindow) : configuredContextWindow;\n";
const USER_CAP_CLAMP_REPLACEMENT =
  `  const contextWindow = configuredContextWindow && (isLocalOllama || lcpUserContextWindowLimit !== undefined) ? Math.min(configuredContextWindow, hookedModel.contextWindow) : configuredContextWindow; ${USER_CAP_MARKER}\n`;
const USER_CAP_NORMALIZE_TOKEN =
  "    model: model2,\n" +
  "    model_settings: modelSettings,\n" +
  "    ...hidden !== undefined ? { hidden } : {},\n";
const USER_CAP_NORMALIZE_REPLACEMENT =
  USER_CAP_NORMALIZE_TOKEN +
  `    ...typeof value.${USER_CAP_FIELD} === "number" ? { ${USER_CAP_FIELD}: value.${USER_CAP_FIELD} } : {}, ${USER_CAP_MARKER}\n`;
const USER_CAP_AGENT_UPDATE_TOKEN =
  "      model_settings: nextModelSettings\n" +
  "    };\n" +
  "    this.agents.set(agentId, updated);\n";
const USER_CAP_AGENT_UPDATE_REPLACEMENT =
  "      model_settings: nextModelSettings\n" +
  "    };\n" +
  `    if (typeof bodyRecord.${USER_CAP_FIELD} === "number") updated.${USER_CAP_FIELD} = bodyRecord.${USER_CAP_FIELD}; ${USER_CAP_MARKER}\n` +
  `    if (bodyRecord.${USER_CAP_FIELD} === null || updated.${USER_CAP_FIELD} !== updated.model_settings.context_window_limit) delete updated.${USER_CAP_FIELD};\n` +
  "    this.agents.set(agentId, updated);\n";
const USER_CAP_CONVERSATION_UPDATE_TOKEN =
  "  if (isStringArray4(bodyRecord.tags)) {\n" +
  "    next.tags = bodyRecord.tags;\n" +
  "  }\n" +
  "  return next;\n" +
  "}";
const USER_CAP_CONVERSATION_UPDATE_REPLACEMENT =
  "  if (isStringArray4(bodyRecord.tags)) {\n" +
  "    next.tags = bodyRecord.tags;\n" +
  "  }\n" +
  `  if (typeof bodyRecord.${USER_CAP_FIELD} === "number") next.${USER_CAP_FIELD} = bodyRecord.${USER_CAP_FIELD}; ${USER_CAP_MARKER}\n` +
  `  if (bodyRecord.${USER_CAP_FIELD} === null || next.${USER_CAP_FIELD} !== next.context_window_limit) delete next.${USER_CAP_FIELD};\n` +
  "  return next;\n" +
  "}";
// A reset (`/context-limit` with no value) stores the catalog default and sends null, which the
// two update sites above turn into a removal. Only the local store gets the field.
const USER_CAP_WRITE = `,\n      ...backend3.store ? { ${USER_CAP_FIELD}: reset ? null : contextWindow } : {} ${USER_CAP_MARKER}\n`;
const USER_CAP_SET_AGENT_TOKEN =
  "    const updatedAgent = await backend3.updateAgent(params.agentId, {\n" +
  "      context_window_limit: contextWindow\n" +
  "    });";
const USER_CAP_SET_AGENT_REPLACEMENT =
  "    const updatedAgent = await backend3.updateAgent(params.agentId, {\n" +
  "      context_window_limit: contextWindow" + USER_CAP_WRITE +
  "    });";
const USER_CAP_SET_CONVERSATION_TOKEN =
  "  const updatedConversation = await backend3.updateConversation(params.conversationId, {\n" +
  "    context_window_limit: contextWindow\n" +
  "  });";
const MODEL_PROFILE_TOKEN =
  "async function resolvePiModelForAgent(modelHandle, modelSettings = {}, options = {}) {\n" +
  "  const concreteModelHandle = ";
const MODEL_PROFILE_REPLACEMENT =
  "async function resolvePiModelForAgent(modelHandle, modelSettings = {}, options = {}) {\n" +
  "  let lcpUserContextWindowLimit;\n" +
  `  if (typeof modelHandle === "string" && modelHandle.startsWith(${JSON.stringify(MODEL_PROFILE_PREFIX)})) { // lcp-model-profile\n` +
  "    const resolveModelProfile = globalThis.__lcpResolveModelProfile;\n" +
  '    if (typeof resolveModelProfile !== "function") {\n' +
  "      throw new Error(`Model profile ${modelHandle} cannot be resolved: the profile-provider mod is not installed on this node.`);\n" +
  "    }\n" +
  `    const { ${USER_CAP_FIELD}: userCap, ...profileSettings } = modelSettings ?? {};\n` +
  '    lcpUserContextWindowLimit = typeof userCap === "number" && Number.isFinite(userCap) && userCap > 0 ? userCap : undefined;\n' +
  "    const bound = resolveModelProfile(modelHandle, profileSettings, lcpUserContextWindowLimit);\n" +
  `    if (!bound || typeof bound.handle !== "string" || !bound.handle || bound.handle.startsWith(${JSON.stringify(MODEL_PROFILE_PREFIX)})) {\n` +
  "      throw new Error(`Model profile ${modelHandle} is not bound to a provider handle on this node. Add it to LETTA_MODEL_PROFILE_BINDINGS.`);\n" +
  "    }\n" +
  "    modelHandle = bound.handle;\n" +
  "    modelSettings = bound.modelSettings ?? {};\n" +
  "  }\n" +
  "  const concreteModelHandle = ";

const USER_CAP_SET_CONVERSATION_REPLACEMENT =
  "  const updatedConversation = await backend3.updateConversation(params.conversationId, {\n" +
  "    context_window_limit: contextWindow" + USER_CAP_WRITE.replace(/\n {6}/, "\n    ") +
  "  });";

// lcp-memory-dir-expand: file tools (Read, Write, Edit, Glob, Grep, ...) expand `$VAR` in a path
// from the App Server's own process.env, where MEMORY_DIR is unset because one process serves
// every agent; only shell children get it. So a literal `$MEMORY_DIR/...`, which the agent-info
// reminder (lcp-memory-dir-token) and skill content (lcp-skill-dir) now print, resolved against
// the cwd. expandPathArgs is the one site every file-tool call and permission check goes through;
// it now fills MEMORY_DIR and LETTA_MEMORY_DIR with the scoped memory root of the agent whose tool
// is running, the same root the shell exports, when the environment does not already carry them.
const MEMORY_DIR_EXPAND_TOKEN =
  "function expandPathArgs(toolName2, toolArgs, workingDirectory, env4 = process.env, homeDir) {\n" +
  "  if (!CWD_FILE_PATH_TOOLS.has(canonicalToolName(toolName2)))\n" +
  "    return toolArgs;\n";
const MEMORY_DIR_EXPAND_MARKER = "// lcp-memory-dir-expand";
const MEMORY_DIR_EXPAND_REPLACEMENT =
  `${MEMORY_DIR_EXPAND_MARKER}: file tools expand $MEMORY_DIR to this agent's memory root on every node.\n` +
  "function __lcpWithMemoryDirEnv(env) {\n" +
  "  if (env.MEMORY_DIR?.trim() && env.LETTA_MEMORY_DIR?.trim()) return env;\n" +
  "  let memoryDir = env.MEMORY_DIR?.trim() || env.LETTA_MEMORY_DIR?.trim() || null;\n" +
  "  if (!memoryDir) {\n" +
  "    try {\n" +
  "      memoryDir = resolveScopedMemoryDir({ env });\n" +
  "    } catch {\n" +
  "      memoryDir = null;\n" +
  "    }\n" +
  "  }\n" +
  "  return memoryDir ? { ...env, MEMORY_DIR: memoryDir, LETTA_MEMORY_DIR: memoryDir } : env;\n" +
  "}\n" +
  MEMORY_DIR_EXPAND_TOKEN +
  "  env4 = __lcpWithMemoryDirEnv(env4); // lcp-memory-dir-expand\n";

// lcp-skill-dir: renderSkillContent substituted the absolute skill dir for <SKILL_DIR> and
// ${CLAUDE_SKILL_DIR} and printed it as "Skill directory:", and the result is persisted in the
// <skill_content> tool result. A skill under this agent's memory root is now addressed as
// $MEMORY_DIR/<relative path>, which shells expand on every node and file tools expand through
// lcp-memory-dir-expand (a precondition site below, so the two never apply apart). Skills found
// anywhere else (bundled, global, project) keep their install path. The resource list already
// holds paths relative to the skill dir. The dir is inserted through a replacer function, so `$&`,
// `$1` or `$$` in a directory name stay literal (stock passed it as a replacement string).
const SKILL_DIR_HELPER_TOKEN = "function renderSkillContent(skillName, skillContent, skillPath, options = {}) {";
const SKILL_DIR_HELPER_REPLACEMENT =
  "// lcp-skill-dir: a skill under this agent's memory root is addressed as $MEMORY_DIR/<path>.\n" +
  "function __lcpHostNeutralSkillDir(skillDir, agentId) {\n" +
  "  try {\n" +
  "    const memoryDir = resolveScopedMemoryDir(agentId ? { agentId } : {});\n" +
  "    if (!memoryDir) return skillDir;\n" +
  '    const slashes = (value) => value.replace(/\\\\/g, "/").replace(/\\/+$/, "");\n' +
  '    const fold = process.platform === "win32" ? (value) => value.toLowerCase() : (value) => value;\n' +
  "    const root = slashes(memoryDir);\n" +
  "    const dir = slashes(skillDir);\n" +
  '    if (fold(dir) === fold(root)) return "$MEMORY_DIR";\n' +
  '    if (fold(dir).startsWith(`${fold(root)}/`)) return `$MEMORY_DIR/${dir.slice(root.length + 1)}`;\n' +
  "  } catch {}\n" +
  "  return skillDir;\n" +
  "}\n" +
  SKILL_DIR_HELPER_TOKEN;
const SKILL_DIR_SUBSTITUTE_TOKEN =
  "  const withSkillDir = skillContent.replace(/<SKILL_DIR>/g, skillDir).replace(/\\$\\{CLAUDE_SKILL_DIR\\}/g, skillDir);";
const SKILL_DIR_SUBSTITUTE_REPLACEMENT =
  "  const lcpSkillDir = __lcpHostNeutralSkillDir(skillDir, options.agentId); // lcp-skill-dir\n" +
  "  const withSkillDir = skillContent.replace(/<SKILL_DIR>/g, () => lcpSkillDir).replace(/\\$\\{CLAUDE_SKILL_DIR\\}/g, () => lcpSkillDir);";
const SKILL_DIR_FOOTER_TOKEN =
  "Skill directory: ${skillDir}\nRelative paths in this skill are relative to the skill directory.";
const SKILL_DIR_FOOTER_REPLACEMENT =
  "Skill directory: ${lcpSkillDir}\nRelative paths in this skill are relative to the skill directory.";

// lcp-system-prompt-tracking: whether an agent's system prompt is a managed preset (and at which
// hash and letta-code version) or custom lived only in the node-local
// $LETTA_CONFIG_DIR/settings.json. The App Server reads it on every turn
// (scheduleManagedSystemPromptUpdate) to decide whether to upgrade agent.system after a
// letta-code bump, so a node without that entry froze a managed prompt as "custom" while the
// node that had it upgraded the prompt. The tracking now lives in the agent record, which
// replicates, as system_prompt_tracking { preset, hash?, version? }. The getters read the record
// first and fall back to settings.json for agents that predate this (copying the entry into the
// record the first time, and only while the refreshed record is still untracked, so it never
// overwrites tracking a peer wrote meanwhile). The setters still write settings.json, then the
// record. A record write that throws puts the previous in-memory record back, so an identical
// retry is not mistaken for a no-op. Local backend only; any other backend keeps settings.json.
const SYSTEM_PROMPT_TRACKING_CLASS_TOKEN = "\nclass SettingsManager {\n";
const SYSTEM_PROMPT_TRACKING_HELPERS =
  "\n// lcp-system-prompt-tracking: per-agent system prompt tracking lives in the agent record.\n" +
  "function __lcpLocalAgentStore() {\n" +
  "  try {\n" +
  "    if (!isLocalBackendEnvEnabled()) return null;\n" +
  "    const store = getBackend()?.store;\n" +
  '    return store && typeof (store.loadAgentRecord ?? store.refreshAgentRecordFromStorage) === "function" && typeof store.persistAgent === "function" && store.agents instanceof Map ? store : null;\n' +
  "  } catch {\n" +
  "    return null;\n" +
  "  }\n" +
  "}\n" +
  "function __lcpWriteSystemPromptTracking(agentId, settings, onlyIfUntracked = false) {\n" +
  "  const store = __lcpLocalAgentStore();\n" +
  "  if (!store) return;\n" +
  "  let previous;\n" +
  "  let next;\n" +
  "  try {\n" +
  "    const record = (store.loadAgentRecord ?? store.refreshAgentRecordFromStorage).call(store, agentId);\n" +
  "    if (!record) return;\n" +
  "    if (onlyIfUntracked && record.system_prompt_tracking !== undefined) return;\n" +
  "    const tracking = {\n" +
  '      preset: settings?.systemPromptPreset ?? "",\n' +
  "      ...settings?.systemPromptHash ? { hash: settings.systemPromptHash } : {},\n" +
  "      ...settings?.systemPromptVersion ? { version: settings.systemPromptVersion } : {}\n" +
  "    };\n" +
  "    if (JSON.stringify(record.system_prompt_tracking ?? null) === JSON.stringify(tracking)) return;\n" +
  "    previous = record;\n" +
  "    next = { ...record, system_prompt_tracking: tracking };\n" +
  "    store.agents.set(agentId, next);\n" +
  "    store.persistAgent(agentId);\n" +
  "  } catch (error4) {\n" +
  "    if (next && store.agents.get(agentId) === next) store.agents.set(agentId, previous);\n" +
  '    debugWarn("settings", `lcp-system-prompt-tracking: could not record system prompt tracking for ${agentId}: ${error4 instanceof Error ? error4.message : String(error4)}`);\n' +
  "  }\n" +
  "}\n" +
  "function __lcpSystemPromptTracking(manager, agentId) {\n" +
  "  const settings = manager.getAgentSettings(agentId);\n" +
  "  const store = __lcpLocalAgentStore();\n" +
  "  let record;\n" +
  "  try {\n" +
  "    record = store && (store.loadAgentRecord ?? store.refreshAgentRecordFromStorage).call(store, agentId);\n" +
  "  } catch {\n" +
  "    record = undefined;\n" +
  "  }\n" +
  "  if (!record) return settings;\n" +
  "  const tracking = record.system_prompt_tracking;\n" +
  '  if (tracking && typeof tracking === "object" && !Array.isArray(tracking)) {\n' +
  "    return {\n" +
  "      systemPromptPreset: tracking.preset || undefined,\n" +
  "      systemPromptHash: tracking.hash || undefined,\n" +
  "      systemPromptVersion: tracking.version || undefined\n" +
  "    };\n" +
  "  }\n" +
  "  if (settings?.systemPromptPreset || settings?.systemPromptHash || settings?.systemPromptVersion) {\n" +
  "    __lcpWriteSystemPromptTracking(agentId, settings, true);\n" +
  "  }\n" +
  "  return settings;\n" +
  "}\n" +
  SYSTEM_PROMPT_TRACKING_CLASS_TOKEN;
const SYSTEM_PROMPT_TRACKING_METHODS_TOKEN =
  "  getSystemPromptPreset(agentId) {\n" +
  "    return this.getAgentSettings(agentId)?.systemPromptPreset;\n" +
  "  }\n" +
  "  getSystemPromptHash(agentId) {\n" +
  "    return this.getAgentSettings(agentId)?.systemPromptHash;\n" +
  "  }\n" +
  "  getSystemPromptVersion(agentId) {\n" +
  "    return this.getAgentSettings(agentId)?.systemPromptVersion;\n" +
  "  }\n" +
  "  setSystemPromptPreset(agentId, preset) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  "      systemPromptPreset: preset,\n" +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "  }\n" +
  "  setManagedSystemPrompt(agentId, prompt) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  "      systemPromptPreset: prompt.preset,\n" +
  "      systemPromptHash: prompt.hash,\n" +
  "      systemPromptVersion: prompt.version\n" +
  "    });\n" +
  "  }\n" +
  "  setSystemPromptCustom(agentId) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  '      systemPromptPreset: "custom",\n' +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "  }\n" +
  "  clearSystemPromptPreset(agentId) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  '      systemPromptPreset: "",\n' +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "  }\n";
const SYSTEM_PROMPT_TRACKING_METHODS_REPLACEMENT =
  "  getSystemPromptPreset(agentId) {\n" +
  "    return __lcpSystemPromptTracking(this, agentId)?.systemPromptPreset; // lcp-system-prompt-tracking\n" +
  "  }\n" +
  "  getSystemPromptHash(agentId) {\n" +
  "    return __lcpSystemPromptTracking(this, agentId)?.systemPromptHash;\n" +
  "  }\n" +
  "  getSystemPromptVersion(agentId) {\n" +
  "    return __lcpSystemPromptTracking(this, agentId)?.systemPromptVersion;\n" +
  "  }\n" +
  "  setSystemPromptPreset(agentId, preset) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  "      systemPromptPreset: preset,\n" +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "    __lcpWriteSystemPromptTracking(agentId, this.getAgentSettings(agentId));\n" +
  "  }\n" +
  "  setManagedSystemPrompt(agentId, prompt) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  "      systemPromptPreset: prompt.preset,\n" +
  "      systemPromptHash: prompt.hash,\n" +
  "      systemPromptVersion: prompt.version\n" +
  "    });\n" +
  "    __lcpWriteSystemPromptTracking(agentId, this.getAgentSettings(agentId));\n" +
  "  }\n" +
  "  setSystemPromptCustom(agentId) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  '      systemPromptPreset: "custom",\n' +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "    __lcpWriteSystemPromptTracking(agentId, this.getAgentSettings(agentId));\n" +
  "  }\n" +
  "  clearSystemPromptPreset(agentId) {\n" +
  "    this.upsertAgentSettings(agentId, {\n" +
  '      systemPromptPreset: "",\n' +
  "      systemPromptHash: null,\n" +
  "      systemPromptVersion: null\n" +
  "    });\n" +
  "    __lcpWriteSystemPromptTracking(agentId, this.getAgentSettings(agentId));\n" +
  "  }\n";
// normalizeAgentRecord rebuilds every loaded record from a whitelist, so the field has to be
// carried through it or the next load (and the persist after it) would drop it.
const SYSTEM_PROMPT_TRACKING_NORMALIZE_TOKEN =
  "    ...compactionSettings !== undefined ? { compaction_settings: compactionSettings } : {}\n" +
  "  };\n" +
  "}";
const SYSTEM_PROMPT_TRACKING_NORMALIZE_REPLACEMENT =
  "    ...compactionSettings !== undefined ? { compaction_settings: compactionSettings } : {},\n" +
  '    ...value.system_prompt_tracking && typeof value.system_prompt_tracking === "object" && !Array.isArray(value.system_prompt_tracking) ? { system_prompt_tracking: { ...value.system_prompt_tracking } } : {} // lcp-system-prompt-tracking\n' +
  "  };\n" +
  "}";

/**
 * One counted patch whose literal sites all match exactly once, applied atomically.
 *
 * @param {string} id the lcp id, for the drift warning
 * @param {{ token: string; replacement: string }[]} sites
 * @param {string} consequence what running without the patch means
 */
// Select a coherent release shape even where individual tokens are shared.
function releaseSites(legacy, current) {
  return { legacy, current };
}

function mapSite(site, rename) {
  return { token: rename(site.token), replacement: rename(site.replacement) };
}

// 0.34.145 retains the current execution state but changed listener and storage sites.
function release145Site(site) {
  if (site.token.startsWith("      close().then")) {
    return mapSite(site, text => text.replace("      close().then(() => {", "      await shutdownMonitors();")
      .replace("        console.log(", "    }\n    console.log("));
  }
  if (site.token.startsWith("  if (params.command.run_id &&")) {
    const pause = `    if (scopedRuntime.queueRuntime.pause({ taskNotifications: true }) === 0)
      return false;
    resolvedDeps.emitRuntimeStateUpdates(scopedRuntime, scope);
    return true;`;
    return {
      token: site.token.replace("!hasPendingApprovals) {\n    return false;", "!hasPendingApprovals) {\n" + pause),
      replacement: site.replacement.replace("    try {", `    if (!params.command.run_id && scopedRuntime.queueRuntime.pause({ taskNotifications: true }) > 0) {
      resolvedDeps.emitRuntimeStateUpdates(scopedRuntime, scope);
      return true;
    }
    try {`),
    };
  }
  return mapSite(site, text => text
    .replaceAll("isStringArray4(bodyRecord.tags)", "isStringArray3(bodyRecord.tags)")
    .replace('event.message_type !== "usage_statistics")', 'event.message_type !== "usage_statistics" && event.message_type !== "stop_reason")')
    .replace('} else {\n          flushPendingProgressText(state2, subagentId);', '} else if (event.message_type !== "stop_reason") {\n          flushPendingProgressText(state2, subagentId);')
    .replace('flushPendingProgressText(state2, subagentId);', 'flushPendingProgressText(state2, subagentId, "commentary");')
    .replaceAll("existsSync31", "existsSync29").replaceAll("statSync12", "statSync11")
    .replaceAll("path33", "path34").replaceAll("openSync5", "openSync4")
    .replaceAll("readSync4", "readSync3").replaceAll("closeSync5", "closeSync4")
    .replace("turnFinishedMessage && preparedTurnFinished && !options.teleportHandoff) {", "turnFinishedMessage)")
    .replaceAll("isRuntimeScope(c.runtime)", "isRuntimeScope2(c.runtime)"));
}

function isRelease145(source) {
  return source.includes("function readJsonlFileSuffix(path34, maxBytes) {");
}

function exactOncePatch(id, sites, consequence) {
  return (state) => {
    const release = Array.isArray(sites) ? sites :
      (state.patched.includes("function newExecutionState(agentId, conversationId, parentAgentId) {") ? sites.current : sites.legacy);
    const choices = release.map(site => Array.isArray(site) ? [...site] : [site]);
    if (isRelease145(state.patched)) {
      for (const group of choices) for (const [index, site] of group.entries()) group[index] = release145Site(site);
    }
    const counts = choices.map(group => group.reduce((n, site) => n + countOccurrences(state.patched, site.token), 0));
    if (!counts.every((count) => count === 1)) {
      state.skippedPatches += 1;
      if (state.warn) process.stderr.write(
        `[letta-code-patch] WARN: ${id} anchors matched ${counts.join(",")} (expected 1 each) in ${state.path} — ` +
        `running without it; ${consequence}\n`,
      );
      return;
    }
    const selected = choices.map(group => group.find(site => state.patched.includes(site.token)));
    for (const { token, replacement } of selected) state.patched = state.patched.replace(token, () => replacement);
    state.appliedPatches += 1;
  };
}

const conversationUuid = exactOncePatch(
  "lcp-conversation-uuid",
  [{ token: CONVERSATION_UUID_TOKEN, replacement: CONVERSATION_UUID_REPLACEMENT }],
  "conversation ids stay node-local counters that collide across nodes",
);

const uiMsgUuid = exactOncePatch(
  "lcp-ui-msg-uuid",
  [{ token: UI_MSG_UUID_TOKEN, replacement: UI_MSG_UUID_REPLACEMENT }],
  "message ids stay node-local counters that can repeat across nodes",
);

const sessionCwd = exactOncePatch(
  "lcp-session-cwd",
  [SESSION_CWD_SITES[0], [SESSION_CWD_SITES[1], mapSite(SESSION_CWD_SITES[1], s => s.replace("input.createdAt", "input2.createdAt"))]],
  "messages.jsonl session lines keep the App Server's absolute cwd",
);

const agentDescription = exactOncePatch(
  "lcp-agent-description",
  [{ token: AGENT_DESCRIPTION_TOKEN, replacement: AGENT_DESCRIPTION_REPLACEMENT }],
  "new agents keep a description that names the creating host's cwd",
);

const memoryDirToken = exactOncePatch(
  "lcp-memory-dir-token",
  [{ token: MEMORY_DIR_TOKEN, replacement: MEMORY_DIR_REPLACEMENT }],
  "the agent-info reminder keeps printing this node's absolute memory root",
);

const modelProfile = exactOncePatch(
  "lcp-model-profile",
  [
    { token: MODEL_PROFILE_TOKEN, replacement: MODEL_PROFILE_REPLACEMENT },
    [{ token: USER_CAP_EFFECTIVE_TOKEN, replacement: USER_CAP_EFFECTIVE_REPLACEMENT }, mapSite({ token: USER_CAP_EFFECTIVE_TOKEN, replacement: USER_CAP_EFFECTIVE_REPLACEMENT }, s => s.replace(/\bagent\b/g, "agent2"))],
    { token: USER_CAP_CLAMP_TOKEN, replacement: USER_CAP_CLAMP_REPLACEMENT },
    { token: USER_CAP_NORMALIZE_TOKEN, replacement: USER_CAP_NORMALIZE_REPLACEMENT },
    { token: USER_CAP_AGENT_UPDATE_TOKEN, replacement: USER_CAP_AGENT_UPDATE_REPLACEMENT },
    [{ token: USER_CAP_CONVERSATION_UPDATE_TOKEN, replacement: USER_CAP_CONVERSATION_UPDATE_REPLACEMENT }, mapSite({ token: USER_CAP_CONVERSATION_UPDATE_TOKEN, replacement: USER_CAP_CONVERSATION_UPDATE_REPLACEMENT }, s => s.replace("isStringArray4", "isStringArray2"))],
    { token: USER_CAP_SET_AGENT_TOKEN, replacement: USER_CAP_SET_AGENT_REPLACEMENT },
    { token: USER_CAP_SET_CONVERSATION_TOKEN, replacement: USER_CAP_SET_CONVERSATION_REPLACEMENT },
  ],
  "profile/<id> handles are not resolved through this node's bindings and a user's context cap is not kept for them; their turns fail against the profile provider's unbound endpoint",
);

const memoryDirExpand = exactOncePatch(
  "lcp-memory-dir-expand",
  [[{ token: MEMORY_DIR_EXPAND_TOKEN, replacement: MEMORY_DIR_EXPAND_REPLACEMENT }, mapSite({ token: MEMORY_DIR_EXPAND_TOKEN, replacement: MEMORY_DIR_EXPAND_REPLACEMENT }, s => s.replaceAll("env4", "env6"))]],
  "file tools resolve a literal $MEMORY_DIR path against the cwd instead of the agent's memory root",
);

const skillDir = exactOncePatch(
  "lcp-skill-dir",
  [
    // Precondition: $MEMORY_DIR skill paths are only usable where file tools expand them.
    { token: MEMORY_DIR_EXPAND_MARKER + ":", replacement: MEMORY_DIR_EXPAND_MARKER + ":" },
    { token: SKILL_DIR_HELPER_TOKEN, replacement: SKILL_DIR_HELPER_REPLACEMENT },
    { token: SKILL_DIR_SUBSTITUTE_TOKEN, replacement: SKILL_DIR_SUBSTITUTE_REPLACEMENT },
    { token: SKILL_DIR_FOOTER_TOKEN, replacement: SKILL_DIR_FOOTER_REPLACEMENT },
  ],
  "skill content persists this node's absolute path for skills under the agent's memory root",
);

const systemPromptTracking = exactOncePatch(
  "lcp-system-prompt-tracking",
  [
    { token: SYSTEM_PROMPT_TRACKING_CLASS_TOKEN, replacement: SYSTEM_PROMPT_TRACKING_HELPERS },
    { token: SYSTEM_PROMPT_TRACKING_METHODS_TOKEN, replacement: SYSTEM_PROMPT_TRACKING_METHODS_REPLACEMENT },
    { token: SYSTEM_PROMPT_TRACKING_NORMALIZE_TOKEN, replacement: SYSTEM_PROMPT_TRACKING_NORMALIZE_REPLACEMENT },
  ],
  "managed system prompt tracking stays in this node's settings.json and does not replicate with the agent",
);

function memoryLineEndings(state) {
  const fsMatch = matchOnce(state.patched, MEMORY_LF_INIT_FS_PATTERN);
  const commitMatch = matchOnce(state.patched, MEMORY_LF_INIT_COMMIT_PATTERN);
  const counts = [MEMORY_LF_PREPARE_HEAD_TOKEN, MEMORY_LF_PREPARE_TAIL_TOKEN]
    .map((token) => countOccurrences(state.patched, token));
  if (!fsMatch || !commitMatch || !counts.every((count) => count === 1)) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: lcp-memory-lf anchors matched initFs=${fsMatch ? 1 : "!1"} ` +
      `initCommit=${commitMatch ? 1 : "!1"} prepare=${counts.join(",")} (expected 1 each) in ${state.path} — ` +
      `running without it; memory repos keep host line endings\n`,
    );
    return;
  }
  const [, existsSync, join] = fsMatch;
  const [commitSite, writeFileSync] = commitMatch;
  state.patched = state.patched
    .replace(MEMORY_LF_PREPARE_HEAD_TOKEN, () => memoryLfHelper(existsSync, join, writeFileSync) + MEMORY_LF_PREPARE_HEAD_TOKEN)
    .replace(MEMORY_LF_PREPARE_TAIL_TOKEN, () => MEMORY_LF_PREPARE_TAIL_REPLACEMENT)
    .replace(commitSite, () => commitSite.replace(
      "  if (pathspecs.length > 0) {",
      `  if (${existsSync}(${join}(params.memoryDir, ".gitattributes"))) pathspecs.push(".gitattributes"); // lcp-memory-lf\n` +
      "  if (pathspecs.length > 0) {",
    ));
  state.appliedPatches += 1;
}

// lcp-conversation-turn-lock: one writer per local conversation, across processes.
//
// letta-code serialises turns per conversation only inside one process (the App Server's
// TurnLifecycle per conversation runtime, HeadlessBackend.activeRunByConversation). A message
// sent with SendAgentMessage on the local backend is a detached `letta -p --conv <id>` child
// with its own LocalStore over the same files. It knows nothing of the turn already running in
// the App Server or in a subagent's headless process, so it starts a second turn at once: its
// startup closes the running turn's pending tool call as "stale" and both processes then
// append to the same transcript (two final assistant messages on one parent).
//
// The lock is a file per conversation key under the OS temp dir (never in the replicated store),
// holding the owner's pid and process start time. It is created complete (written to a temp file,
// then hard-linked into place), a dead owner's lock is reclaimed, and a file that cannot be
// parsed is reclaimed once it is older than a few seconds. Holders:
//  - an App Server turn, inside handleIncomingMessageInner once its lifecycle lease has begun.
//    While it waits the turn is already the conversation's active turn: clients see it (loop
//    status plus a "waiting" status notice) and the stock cancel aborts the lease signal, which
//    ends the wait and finishes the turn as cancelled. It is released in the turn's last finally.
//  - a `letta -p` run from the moment its conversation is known until the process exits, so
//    its stale-approval recovery and its turn only ever run when no other turn is live.
// HeadlessBackend.executeConversationTurn refuses with the stock "busy with another active run"
// error while another live process holds the key, cancelConversation does not settle tool calls
// of a conversation whose turn belongs to another process, and the App Server's sync-time approval
// recovery leaves such a conversation alone instead of caching denials for its live tool calls.
// SendAgentMessage reports `queued` instead of `spawned` when the target has a turn in progress.
// That label is a sample taken at send time: a target whose previous spawned message is still
// starting has not taken the lock yet and is reported `spawned`, though the new message will wait
// behind it. The lock, not the label, is what keeps one writer on the transcript.
const TURN_LOCK_MARK = "// lcp-conversation-turn-lock";

const TURN_LOCK_HELPER = `
${TURN_LOCK_MARK}: cross-process turn lock per local conversation.
globalThis.__lcpTurnLock ??= (() => {
  const getBuiltin = typeof process.getBuiltinModule === "function" ? process.getBuiltinModule : null;
  if (!getBuiltin) {
    process.stderr.write("[lcp-turn-lock] WARN: process.getBuiltinModule unavailable; conversations are not locked across processes\\n");
    return { acquire: async () => () => {}, holder: () => null, heldElsewhere: () => false, assertNotHeldElsewhere: () => {}, acquireForHeadless: async () => {} };
  }
  const fs = getBuiltin("node:fs");
  const path = getBuiltin("node:path");
  const os = getBuiltin("node:os");
  const crypto = getBuiltin("node:crypto");
  const POLL_MS = 250;
  const NOTICE_MS = 30000;
  const RECLAIM_GUARD_STALE_MS = 10000;
  const UNREADABLE_STALE_MS = 5000;
  const startTime = (pid) => {
    try {
      return fs.readFileSync("/proc/" + pid + "/stat", "utf8").split(") ").pop().split(" ")[19] ?? null;
    } catch {
      return null;
    }
  };
  const self = { pid: process.pid, start: startTime(process.pid), token: crypto.randomUUID() };
  const held = new Map();
  const storageDirOf = (backend) => {
    try {
      return typeof backend?.getLocalStorageDir === "function" ? backend.getLocalStorageDir() ?? null : null;
    } catch {
      return null;
    }
  };
  // The same key the local store uses; a default conversation without an agent id resolves the
  // agent the way the backend does for its own turns.
  const conversationKey = (backend, agentId, conversationId) => {
    const id = conversationId || "default";
    if (id !== "default") return "conversation:" + id;
    let agent = agentId;
    if (!agent) {
      try {
        agent = backend?.store?.resolveAgentIdForConversation?.("default") ?? null;
      } catch {
        agent = null;
      }
    }
    return agent ? "default:" + agent : null;
  };
  const lockFile = (storageDir, key) => {
    const uid = typeof process.getuid === "function" ? process.getuid() : "user";
    const digest = crypto.createHash("sha256").update(path.resolve(storageDir) + "\\0" + key).digest("hex").slice(0, 40);
    return path.join(os.tmpdir(), "letta-turn-locks-" + uid, digest + ".lock");
  };
  const hasFieldOfType = (value, field, type) => typeof value?.[field] === type;
  const isOwnerRecord = (value) => hasFieldOfType(value, "pid", "number") && hasFieldOfType(value, "token", "string");
  const parseOwner = (text) => {
    try {
      const owner = JSON.parse(text);
      return isOwnerRecord(owner) ? owner : null;
    } catch {
      return null;
    }
  };
  const mtimeOf = (file) => {
    try {
      return fs.statSync(file).mtimeMs;
    } catch {
      return null;
    }
  };
  const readOwner = (file) => {
    let text;
    try {
      text = fs.readFileSync(file, "utf8");
    } catch (error) {
      if (error?.code === "ENOENT") return null;
      return { unreadable: true, mtimeMs: null };
    }
    return parseOwner(text) ?? { unreadable: true, mtimeMs: mtimeOf(file) };
  };
  const ownerAlive = (owner) => {
    if (!owner) return false;
    if (owner.unreadable) return true;
    try {
      process.kill(owner.pid, 0);
    } catch (error) {
      if (error?.code !== "EPERM") return false;
    }
    if (owner.start) {
      const current = startTime(owner.pid);
      if (current !== null && current !== owner.start) return false;
    }
    return true;
  };
  // An unparseable file is honoured only while it may be a writer mid-create: an mtime more than
  // UNREADABLE_STALE_MS away from now in either direction (clock skew, a copied file) is stale.
  const stale = (owner) => owner.unreadable
    ? owner.mtimeMs !== null && Math.abs(Date.now() - owner.mtimeMs) > UNREADABLE_STALE_MS
    : !ownerAlive(owner);
  const sameOwner = (a, b) => a.unreadable ? b.unreadable === true : b.token === a.token;
  const unlinkQuietly = (file) => {
    try { fs.unlinkSync(file); } catch {}
  };
  const dropExpiredGuard = (guard) => {
    try {
      if (Date.now() - fs.statSync(guard).mtimeMs > RECLAIM_GUARD_STALE_MS) fs.unlinkSync(guard);
    } catch {}
  };
  // True when this process now holds the reclaim guard; a guard another process holds is dropped
  // only once it is old enough to be abandoned.
  const takeReclaimGuard = (guard) => {
    try {
      fs.writeFileSync(guard, String(process.pid), { flag: "wx", mode: 0o600 });
      return true;
    } catch (error) {
      if (error?.code !== "EEXIST") throw error;
      dropExpiredGuard(guard);
      return false;
    }
  };
  const reclaimMessage = (file, seen) => seen.unreadable
    ? "[lcp-turn-lock] reclaimed an unreadable turn lock " + file + "\\n"
    : "[lcp-turn-lock] reclaimed the turn lock of dead pid " + seen.pid + " (" + (seen.holder ?? "unknown") + ")\\n";
  const reclaimUnderGuard = (file, seen) => {
    const now = readOwner(file);
    if (!now) return;
    if (!sameOwner(seen, now) || !stale(now)) return;
    fs.unlinkSync(file);
    process.stderr.write(reclaimMessage(file, seen));
  };
  const reclaimIfStale = (file, seen) => {
    const guard = file + ".reclaim";
    if (!takeReclaimGuard(guard)) return;
    try {
      reclaimUnderGuard(file, seen);
    } finally {
      unlinkQuietly(guard);
    }
  };
  // Atomic create with content: the lock file never exists half-written.
  const createLock = (file, content) => {
    const temp = file + "." + process.pid + "." + crypto.randomUUID() + ".tmp";
    try {
      fs.writeFileSync(temp, content, { flag: "wx", mode: 0o600 });
      fs.linkSync(temp, file);
      return true;
    } catch (error) {
      if (error?.code === "EEXIST") return false;
      throw error;
    } finally {
      try { fs.unlinkSync(temp); } catch {}
    }
  };
  const tryTake = (file, holder, key) => {
    fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
    if (createLock(file, JSON.stringify({ ...self, holder, key, at: new Date().toISOString() }))) return null;
    const owner = readOwner(file);
    if (!owner) return { retryNow: true };
    if (stale(owner)) {
      reclaimIfStale(file, owner);
      return readOwner(file) === null ? { retryNow: true } : owner;
    }
    return owner;
  };
  const releaseFile = (file) => {
    const count = (held.get(file) ?? 0) - 1;
    if (count > 0) {
      held.set(file, count);
      return;
    }
    held.delete(file);
    try {
      if (readOwner(file)?.token === self.token) fs.unlinkSync(file);
    } catch {}
  };
  process.once("exit", () => {
    for (const file of [...held.keys()]) {
      held.set(file, 1);
      releaseFile(file);
    }
  });
  const abortError = (signal) => signal.reason ?? Object.assign(new Error("The turn lock wait was aborted"), { name: "AbortError" });
  const sleep = (ms, signal) => new Promise((resolve, reject) => {
    if (signal?.aborted) return reject(abortError(signal));
    const onAbort = () => {
      clearTimeout(timer);
      reject(abortError(signal));
    };
    const timer = setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal?.addEventListener("abort", onAbort, { once: true });
  });
  const describe = (owner) => owner.unreadable ? "an unreadable lock" : "pid " + owner.pid + " (" + (owner.holder ?? "unknown") + ")";
  const makeRelease = (file) => {
    let released = false;
    return () => {
      if (released) return;
      released = true;
      releaseFile(file);
    };
  };
  // One take attempt: a failure to use the lock at all is reported once and ends the wait.
  const attemptTake = (wait) => {
    try {
      return { owner: tryTake(wait.file, wait.holder, wait.key) };
    } catch (error) {
      process.stderr.write("[lcp-turn-lock] ERROR: cannot use the turn lock for " + wait.key + " (" + (error?.message ?? error) + "); running this turn unlocked\\n");
      return { failed: true };
    }
  };
  const takeOwnership = (wait) => {
    held.set(wait.file, 1);
    if (wait.waited) process.stderr.write("[lcp-turn-lock] " + wait.holder + " acquired " + wait.key + " after waiting " + (Date.now() - wait.startedWaiting) + "ms\\n");
    return makeRelease(wait.file);
  };
  const noteBusy = (wait, owner) => {
    if (!wait.waited) {
      wait.waited = true;
      try { wait.options.onWait?.(owner); } catch {}
    }
    if (wait.noticed || Date.now() - wait.startedWaiting < NOTICE_MS) return;
    wait.noticed = true;
    process.stderr.write("[lcp-turn-lock] " + wait.holder + " is waiting for the turn of " + describe(owner) + " on " + wait.key + "\\n");
  };
  const lockTarget = (backend, agentId, conversationId) => {
    const storageDir = storageDirOf(backend);
    const key = conversationKey(backend, agentId, conversationId);
    return storageDir && key ? { file: lockFile(storageDir, key), key } : null;
  };
  const throwIfAborted = (signal) => {
    if (signal?.aborted) throw abortError(signal);
  };
  const reenter = (file) => {
    held.set(file, held.get(file) + 1);
    return makeRelease(file);
  };
  /**
   * Waits until this process owns the conversation and returns the release function.
   * options.signal ends the wait with its abort reason; options.onWait(owner) runs once when the
   * conversation is first found busy.
   */
  async function acquire(backend, agentId, conversationId, holder, options = {}) {
    const target = lockTarget(backend, agentId, conversationId);
    if (!target) return () => {};
    const { file, key } = target;
    if (held.has(file)) return reenter(file);
    const wait = { file, holder, key, options, startedWaiting: Date.now(), waited: false, noticed: false };
    for (;;) {
      throwIfAborted(options.signal);
      const attempt = attemptTake(wait);
      if (attempt.failed) return () => {};
      if (attempt.owner === null) return takeOwnership(wait);
      if (!attempt.owner.retryNow) {
        noteBusy(wait, attempt.owner);
        await sleep(POLL_MS, options.signal);
      }
    }
  }
  function holder(backend, agentId, conversationId) {
    const target = lockTarget(backend, agentId, conversationId);
    if (!target) return null;
    const { file } = target;
    if (held.has(file)) return { pid: process.pid, holder: "this process" };
    const owner = readOwner(file);
    return ownerAlive(owner) ? owner : null;
  }
  // cancelConversation takes a conversation id, or an agent id for the default conversation.
  function heldElsewhere(backend, conversationOrAgentId) {
    for (const [agentId, conversationId] of [[null, conversationOrAgentId], [conversationOrAgentId, "default"]]) {
      if (conversationId === "default" && !agentId) continue;
      const owner = holder(backend, agentId, conversationId);
      if (owner && owner.pid !== process.pid) return true;
    }
    return false;
  }
  function assertNotHeldElsewhere(backend, conversationId, agentId) {
    const owner = holder(backend, agentId, conversationId);
    if (owner && owner.pid !== process.pid) {
      throw new Error("Conversation " + conversationId + " is busy with another active run (a turn in " + describe(owner) + ")");
    }
  }
  async function acquireForHeadless(backend, agentId, conversationId, options) {
    if (options.remote) return;
    if (options.bidirectional) {
      process.stderr.write("[lcp-turn-lock] WARN: --input-format stream-json sessions do not hold the conversation turn lock\\n");
      return;
    }
    await acquire(backend, agentId, conversationId, "letta -p pid " + process.pid);
  }
  return { acquire, holder, heldElsewhere, assertNotHeldElsewhere, acquireForHeadless };
})();
`;

const TURN_LOCK_WAIT_NOTICE =
  '"Waiting for the turn already running on this conversation (" + (lcpOwner.unreadable ? "unknown owner" : lcpOwner.holder ?? "pid " + lcpOwner.pid) + ") to finish."';

const TURN_LOCK_SITES = [
  {
    // App Server: the release slot, declared before the turn body's try.
    token:
      "  try {\n" +
      "    runtime.lastTerminalLoopErrorMessage = null;\n" +
      "    runtime.lastTerminalLoopErrorRunId = null;\n",
    replacement:
      `  let lcpReleaseTurnLock = () => {}; ${TURN_LOCK_MARK}\n` +
      "  try {\n" +
      "    runtime.lastTerminalLoopErrorMessage = null;\n" +
      "    runtime.lastTerminalLoopErrorRunId = null;\n",
  },
  {
    // App Server: wait inside the turn, after its lease began and its state went out, before the
    // turn touches the store. Stop aborts turnAbortSignal; the catch below finishes it as cancelled.
    token:
      "    telemetry.setCurrentAgentId(agentId ?? null);\n" +
      "    let turnToolContextId = null;\n" +
      "    const setup = await prepareListenerTurn({\n",
    replacement:
      "    telemetry.setCurrentAgentId(agentId ?? null);\n" +
      "    lcpReleaseTurnLock = await globalThis.__lcpTurnLock.acquire(getBackend(), agentId, conversationId, \"app-server pid \" + process.pid, {\n" +
      "      signal: turnAbortSignal,\n" +
      `      onWait: (lcpOwner) => emitStatusDelta(socket, runtime, { message: ${TURN_LOCK_WAIT_NOTICE}, level: "info", agentId: agentId ?? undefined, conversationId })\n` +
      `    }); ${TURN_LOCK_MARK}\n` +
      "    let turnToolContextId = null;\n" +
      "    const setup = await prepareListenerTurn({\n",
  },
  {
    // App Server: release in the turn's last finally, after its terminal and cleanup ran.
    token:
      "    } finally {\n" +
      "      releaseListenerTurnContext({ runtime, agentId, conversationId });\n" +
      "    }\n" +
      "    evictConversationRuntimeIfIdle(runtime);\n" +
      "  }\n" +
      "}\n" +
      "var init_turn = __esm(() => {\n",
    replacement:
      "    } finally {\n" +
      "      releaseListenerTurnContext({ runtime, agentId, conversationId });\n" +
      `      lcpReleaseTurnLock(); ${TURN_LOCK_MARK}\n` +
      "    }\n" +
      "    evictConversationRuntimeIfIdle(runtime);\n" +
      "  }\n" +
      "}\n" +
      "var init_turn = __esm(() => {\n",
  },
  {
    // letta -p: the conversation is known here and nothing has touched its transcript yet; the
    // stale-approval recovery and the turn come after.
    token:
      '  markMilestone("HEADLESS_CONVERSATION_READY");\n' +
      "  setConversationId(conversationId);\n",
    replacement:
      '  markMilestone("HEADLESS_CONVERSATION_READY");\n' +
      `  await globalThis.__lcpTurnLock.acquireForHeadless(backend3, agent.id, conversationId, { remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); ${TURN_LOCK_MARK}\n` +
      "  setConversationId(conversationId);\n",
  },
  {
    // Any other path into a local turn refuses while another live process owns the conversation.
    token:
      "    if (activeRun && !isTerminalRun(activeRun)) {\n" +
      "      throw new Error(`Conversation ${conversationId} already has an active run (${activeRun.id})`);\n" +
      "    }\n",
    replacement:
      "    if (activeRun && !isTerminalRun(activeRun)) {\n" +
      "      throw new Error(`Conversation ${conversationId} already has an active run (${activeRun.id})`);\n" +
      "    }\n" +
      `    globalThis.__lcpTurnLock.assertNotHeldElsewhere(this, conversationId, turnAgentId); ${TURN_LOCK_MARK}\n`,
  },
  {
    // A cancel with no local run must not close the tool calls of another process's live turn
    // (Stop on an App Server turn that was still waiting for the lock lands here).
    token:
      "    } else {\n" +
      "      this.store.settleInterruptedToolCalls(conversationIdOrAgentId);\n" +
      "    }\n" +
      "    if (runId) {\n",
    replacement:
      `    } else if (!globalThis.__lcpTurnLock.heldElsewhere(this, conversationIdOrAgentId)) { ${TURN_LOCK_MARK}\n` +
      "      this.store.settleInterruptedToolCalls(conversationIdOrAgentId);\n" +
      "    }\n" +
      "    if (runId) {\n",
  },
  {
    // App Server sync (runtime_start, reconnect) reads a pending tool call in the transcript as a
    // stale approval to close. A call that belongs to another process's live turn is not stale:
    // treat that conversation as busy, the way the stock check treats a local active turn.
    token:
      "  const sameActiveScope = runtime.agentId === scope.agent_id && runtime.conversationId === scope.conversation_id;\n" +
      "  if (sameActiveScope && runtime.turnLifecycle.kind !== \"idle\") {\n" +
      "    clearRecoveredApprovalState(runtime);\n" +
      "    return;\n" +
      "  }\n",
    replacement:
      "  const sameActiveScope = runtime.agentId === scope.agent_id && runtime.conversationId === scope.conversation_id;\n" +
      "  if (sameActiveScope && runtime.turnLifecycle.kind !== \"idle\") {\n" +
      "    clearRecoveredApprovalState(runtime);\n" +
      "    return;\n" +
      "  }\n" +
      `  if (globalThis.__lcpTurnLock.holder(resolvedDeps.getBackend(), scope.agent_id, scope.conversation_id)) { ${TURN_LOCK_MARK}\n` +
      "    clearRecoveredApprovalState(runtime);\n" +
      "    return;\n" +
      "  }\n",
  },
  {
    // SendAgentMessage on the local backend: say the message is queued when the target is busy.
    token:
      "      (deps.spawnLocal ?? spawnDetached)(launcher.command, launcher.args);\n" +
      "      return {\n" +
      "        content: JSON.stringify({\n" +
      '          status: "spawned",\n' +
      "          conversation_id: destination.conversationId\n" +
      "        }),\n",
    replacement:
      `      const lcpBusyTurn = globalThis.__lcpTurnLock.holder(backend3, destination.agentId, destination.conversationId); ${TURN_LOCK_MARK}\n` +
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
      "        }),\n",
  },
];

const TURN_LOCK_CURRENT_ENTRY = "  try {\n" +
      "    const nextSlice = listenerWorkBudget.enter();\n" +
      "    if (nextSlice) {\n" +
      "      await nextSlice;\n" +
      "      if (finishIfInterrupted())\n" +
      "        return;\n" +
      "    }\n" +
      "    runtime.lastTerminalLoopErrorMessage = null;\n" +
      "    runtime.lastTerminalLoopErrorRunId = null;\n";
const TURN_LOCK_CURRENT = [
  {
    // App Server: the release slot, declared before the turn body's try.
    token: TURN_LOCK_CURRENT_ENTRY,
    replacement:
      '  let lcpReleaseTurnLock = () => {}; // lcp-conversation-turn-lock\n' +
      TURN_LOCK_CURRENT_ENTRY,
  },
  {
    // App Server: wait inside the turn, after its lease began and its state went out, before the
    // turn touches the store. Stop aborts turnAbortSignal; the catch below finishes it as cancelled.
    token:
      "    telemetry.setCurrentAgentId(agentId ?? null);\n" +
      "    let turnToolContextId = null;\n" +
      "    const queuedConsumer = () => createQueuedTurnConsumer({\n",
    replacement:
      "    telemetry.setCurrentAgentId(agentId ?? null);\n" +
      "    lcpReleaseTurnLock = await globalThis.__lcpTurnLock.acquire(getBackend(), agentId, conversationId, \"app-server pid \" + process.pid, {\n" +
      "      signal: turnAbortSignal,\n" +
      `      onWait: (lcpOwner) => emitStatusDelta(socket, runtime, { message: ${TURN_LOCK_WAIT_NOTICE}, level: "info", agentId: agentId ?? undefined, conversationId })\n` +
      `    }); ${TURN_LOCK_MARK}\n` +
      "    let turnToolContextId = null;\n" +
      "    const queuedConsumer = () => createQueuedTurnConsumer({\n",
  },
  {
    // App Server: release in the turn's last finally, after its terminal and cleanup ran.
    token:
      "  } finally {\n" +
      "    await finalizer2.close(connectionId, msgRunIds.at(-1));\n" +
      "  }\n" +
      "}\n" +
      "var init_turn = __esm(() => {\n",
    replacement:
      "  } finally {\n" +
      "    try { await finalizer2.close(connectionId, msgRunIds.at(-1)); } finally { lcpReleaseTurnLock(); } // lcp-conversation-turn-lock\n" +
      "  }\n" +
      "}\n" +
      "var init_turn = __esm(() => {\n",
  },
  {
    // letta -p: the conversation is known here and nothing has touched its transcript yet; the
    // stale-approval recovery and the turn come after.
    token:
      '  markMilestone("HEADLESS_CONVERSATION_READY");\n' +
      "  setConversationId(conversationId);\n",
    replacement:
      '  markMilestone("HEADLESS_CONVERSATION_READY");\n' +
      `  await globalThis.__lcpTurnLock.acquireForHeadless(backend3, agent2.id, conversationId, { remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); ${TURN_LOCK_MARK}\n` +
      "  setConversationId(conversationId);\n",
  },
  {
    ...TURN_LOCK_SITES[4],
  },
  {
    ...TURN_LOCK_SITES[5],
  },
  {
    ...TURN_LOCK_SITES[6],
  },
  {
    // SendAgentMessage on the local backend: say the message is queued when the target is busy.
    token:
      "      (deps.spawnLocal ?? spawnDetached)(launcher.command, launcher.args, ...files.length ? [files.map((file2) => file2.source)] : []);\n" +
      "      return {\n" +
      "        content: JSON.stringify({\n" +
      '          status: "spawned",\n' +
      "          conversation_id: destination.conversationId\n" +
      "        }),\n",
    replacement:
      `      const lcpBusyTurn = globalThis.__lcpTurnLock.holder(backend, destination.agentId, destination.conversationId); ${TURN_LOCK_MARK}\n` +
      "      (deps.spawnLocal ?? spawnDetached)(launcher.command, launcher.args, ...files.length ? [files.map((file2) => file2.source)] : []);\n" +
      "      return {\n" +
      "        content: JSON.stringify(lcpBusyTurn ? {\n" +
      '          status: "queued",\n' +
      "          conversation_id: destination.conversationId,\n" +
      '          delivery: "after_current_turn",\n' +
      "          note: \"The recipient had a turn in progress when you sent this. Your message waits and runs as one of the recipient's next turns, in order; don't resend it.\"\n" +
      "        } : {\n" +
      '          status: "spawned",\n' +
      "          conversation_id: destination.conversationId\n" +
      "        }),\n",
  },
];

// A private local transport into the normal App Server connection handler. Pin retries to
// one server generation: a replacement may not have the old process's admission ledger.
export async function lcpMessageEndpoint(publish, storage = getLocalBackendStorageDir(), serve = () => createServer8()) {
  const fs = await import('node:fs');
  const path = await import('node:path');
  const os = await import('node:os');
  const crypto = await import('node:crypto');
  const uid = process.getuid();
  const digest = crypto.createHash('sha256').update(path.resolve(storage)).digest('hex').slice(0,24);
  const dir = path.join(os.tmpdir(), 'letta-msg-' + uid + '-' + digest);
  if (publish) fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const st = fs.lstatSync(dir);
  if (!st.isDirectory() || st.uid !== uid || (st.mode & 0o777) !== 0o700) throw Error('Unsafe turn socket directory');
  // Per-generation names double as discovery records: no shared pointer to race on close.
  const entries = fs.readdirSync(dir, {withFileTypes:true})
    .filter(e => e.isSocket() && /^[0-9]{13}-[a-f0-9]{16}$/.test(e.name))
    .map(e => path.join(dir,e.name)).sort().reverse();
  const net = await import('node:net');
  for (const entry of entries) {
    const dead = await new Promise(resolve => {
      const probe = net.createConnection(entry);
      probe.setTimeout(500, () => { probe.destroy(); resolve(false); });
      probe.once('connect', () => { probe.destroy(); resolve(false); });
      probe.once('error', err => resolve(err.code === 'ECONNREFUSED' || err.code === 'ENOENT'));
    });
    if (!dead && !publish) return entry;
    if (dead && publish) fs.rmSync(entry, {force:true});
  }
  if (!publish) throw Error('No turn socket');
  const name = Date.now() + '-' + crypto.randomBytes(8).toString('hex');
  const endpoint = path.join(dir, name);
  if (Buffer.byteLength(endpoint) > 100) throw Error('Socket path too long');
  const listener = serve();
  listener.on('upgrade', publish.upgrade);
  await new Promise((resolve, reject) => listener.once('error', reject).listen(endpoint, resolve));
  publish.owner.once('close', () => listener.close());
}

export async function lcpTarget(backend, destination) {
  const { agentId, conversationId } = destination;
  if (conversationId === 'default') {
    const agent = await backend.retrieveAgent(agentId, { include: ["agent.tags"] });
    if (agent.tags?.includes("role:subagent")) return null;
    return agentId;
  }
  const target = await backend.retrieveConversation(conversationId);
  if (target.is_subagent || !target.agent_id) return null;
  if (agentId && agentId !== target.agent_id) throw Error('Target agent does not own conversation');
  return target.agent_id;
}

// Reject before sending if the target differs from an ordinary detached launch.
export function lcpModeMatches(headers, actual) {
  return headers['x-turn-mode'] === actual;
}

export function lcpReadFrame(data) {
  try { return JSON.parse(data.toString()); } catch { return null; }
}

async function lcpSendMessage(agentId, conversationId, text, files) {
  let endpoint;
  try { endpoint = await lcpMessageEndpoint(); } catch { return null; }
  const id = globalThis.crypto.randomUUID();
  const mode = await loadPermissionMode(getCurrentWorkingDirectory()) ?? DEFAULT_PERMISSION_MODE;
  const headers = {'x-turn-agent':agentId, 'x-turn-conversation':conversationId, 'x-turn-mode':mode};
  const content = await agentFileContent(text, files);
  const input = JSON.stringify({type:'input', request_id:id,
    runtime:{agent_id:agentId, conversation_id:conversationId},
    payload:{kind:'create_message', messages:[{role:'user', content, client_message_id:id, otid:id}]}});
  const until = Date.now() + 30000;
  let sent = false;
  let delay = 100;
  do {
    const ack = await new Promise(resolve => {
      const ws = new WebSocket15('ws+unix://' + endpoint + ':/ws', {headers});
      let done = false;
      const finish = result => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve(result);
        ws.terminate();
      };
      const timer = setTimeout(() => finish(null), Math.min(5000, until - Date.now()));
      ws.on('error', () => finish(null));
      ws.on('close', () => finish(null));
      ws.on('open', () => {
        if (done) return;
        sent = true;
        ws.send(input);
      });
      ws.on('message', data => {
        const frame = lcpReadFrame(data);
        if (frame?.request_id === id && frame.type === 'input_accepted') finish(frame);
      });
    });
    if (ack) return ack.accepted ? {status:'queued', conversation_id:conversationId} :
      {status:'error', error:ack.error ?? 'Input refused', conversation_id:conversationId};
    if (!sent) return null;
    await new Promise(resolve => setTimeout(resolve, Math.min(delay, until - Date.now())));
    delay = Math.min(delay * 2, 2000);
  } while (Date.now() < until);
  return {status:'unconfirmed', conversation_id:conversationId, note:'The message may have arrived; check the recipient messages before sending again.'};
}

function agentMessageTurns(state) {
  if (state.patched.includes('async function lcpMessageEndpoint(')) return;
  const edits = [
    ['  const baseUrl = `ws://${listen.host}:${address.port}`;', `
  if (isLocalBackendEnabled() && process.platform !== 'win32') {
    await lcpMessageEndpoint({owner:server2, upgrade:(request, socket, head) => {
      if (request.headers.origin !== undefined) return socket.destroy();
      const headers = request.headers;
      const target = getConversationPermissionModeState(runtime, headers['x-turn-agent'], headers['x-turn-conversation']);
      if (!lcpModeMatches(headers, target.mode)) return socket.destroy();
      // The sender hangs up once its input is accepted. Without another open connection the server then drops the
      // turn with its message, so nobody watching means: refuse here, and the sender starts the stock detached turn.
      const scope = {agent_id:headers['x-turn-agent'], conversation_id:headers['x-turn-conversation']};
      if (getSubscribedListenerConnections(runtime, scope).length === 0) return socket.destroy();
      wss.handleUpgrade(request, socket, head, handleWebSocketConnection);
    }}).catch(() => options.onLog?.('Local turn socket unavailable'));
  }`],
    ['    if (!backend.capabilities.environmentRouting) {\n      const launcher = resolveLettaCliLauncher(buildLocalSendArgs(destination, buildAgentSendReminder(sender, true) + args.message));', `
      const recipient = await lcpTarget(backend, destination);
      const receipt = recipient && await lcpSendMessage(recipient, destination.conversationId, buildAgentSendReminder(sender, true) + args.message, files);
      if (receipt) return {content:JSON.stringify(receipt), status:receipt.status === 'error' ? 'error' : 'success'};`],
  ];
  if (edits.some(([token]) => countOccurrences(state.patched, token) !== 1)) {
    state.skippedPatches++;
    if (state.warn) process.stderr.write('[letta-code-patch] WARN: agentMessageTurns anchors changed\n');
    return;
  }
  for (const [token, addition] of edits) state.patched = state.patched.replace(token, () => token + addition);
  state.patched = injectHelperAfterShebang(state.patched, `${lcpReadFrame}\n${lcpModeMatches}\n${lcpTarget}\n${lcpMessageEndpoint}\n${lcpSendMessage}\n`);
  state.appliedPatches++;
}

function conversationTurnLock(state) {
  if (state.patched.includes(TURN_LOCK_MARK)) return;
  const sites = state.patched.includes("function newExecutionState(agentId, conversationId, parentAgentId) {") ? [...TURN_LOCK_CURRENT] : TURN_LOCK_SITES;
  if (isRelease145(state.patched)) {
    // Sync recovery now claims its own owner; decline before it races a headless holder.
    const token = '  await withSyncRecovery(runtime, async (owner2) => {';
    sites[6] = { token, replacement: `  if (globalThis.__lcpTurnLock.holder(getBackend(), agentId, conversationId)) throw declined; ${TURN_LOCK_MARK}
${token}` };
  }
  const counts = sites.map(({ token }) => countOccurrences(state.patched, token));
  if (!counts.every((count) => count === 1)) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: lcp-conversation-turn-lock anchors matched ${counts.join(",")} (expected 1 each) in ${state.path} — ` +
      `running without it; a message to a busy local agent starts a concurrent turn on its conversation\n`,
    );
    return;
  }
  for (const { token, replacement } of sites) state.patched = state.patched.replace(token, () => replacement);
  state.patched = injectHelperAfterShebang(state.patched, TURN_LOCK_HELPER);
  state.appliedPatches += 1;
}

// Only ordinary creation and user sends produce routing receipts. Never enqueue a second wake.
function mailboxChatReceipts(state) {
  if (state.patched.includes('globalThis.__mailboxChatReceipt?.(')) return;
  const receipts = [
    ['    this.persistConversationState(conversation.id, agentId);\n    return conversation;', 'created', 'body'],
    ['    this.pushLocalMessage(conversation.id, agentId, localMessage);\n    return localMessage;', 'sent', 'localMessage.otid'],
  ];
  const counts = receipts.map(([anchor]) => countOccurrences(state.patched, anchor));
  if (counts.some(count => count !== 1)) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: lcp-mailbox-chat-receipts anchors matched ${counts.join(',')} (expected 1 each) in ${state.path} — mailbox routing receipts unavailable\n`,
    );
    return;
  }
  for (const [anchor, operation, argument] of receipts) {
    state.patched = state.patched.replace(anchor, () => anchor.replace('    return ',
      `    globalThis.__mailboxChatReceipt?.("${operation}", conversation, ${argument});\n    return `));
  }
  state.appliedPatches += 1;
}

// lcp-live-tokens: a LOCAL subagent reported total_tokens only when it finished (handleResultEvent,
// on the final result envelope, was the sole writer), so the Background tasks card showed no tokens
// while it ran. Each usage_statistics stream message carries one model call's tokens (step_count:
// 1), so the running total is their sum and the cumulative result envelope still wins at
// completion. The total lives on state2 (per subagent, dropped when the child exits), only the
// number is read, and the write never goes below the reported total (a retry reuses the id).
const liveTokens = exactOncePatch("lcp-live-tokens", releaseSites([
  { token: "    const state2 = {\n      agentId: existingAgentId || null,\n      conversationId: existingConversationId || null,\n      finalResult: null,\n      finalError: null,\n      enqueueReceipt: null,\n      resultStats: null,\n      displayedToolCalls: new Set,\n      toolCallStatuses: new Map\n    };", replacement: "    const state2 = {\n      agentId: existingAgentId || null,\n      conversationId: existingConversationId || null,\n      finalResult: null,\n      finalError: null,\n      enqueueReceipt: null,\n      resultStats: null,\n      usageTokens: 0, // lcp-live-tokens\n      displayedToolCalls: new Set,\n      toolCallStatuses: new Map\n    };" },
  { token: '        if (event.message_type === "assistant_message" || event.message_type === "reasoning_message") {\n          handleTextChunk(event, state2, subagentId);\n        } else if (event.message_type !== "usage_statistics") {\n          flushPendingProgressText(state2, subagentId);\n        }', replacement: '        if (event.message_type === "assistant_message" || event.message_type === "reasoning_message") {\n          handleTextChunk(event, state2, subagentId);\n        } else if (event.message_type === "usage_statistics") { // lcp-live-tokens\n          recordLiveUsageStatistics(event, state2, subagentId);\n        } else {\n          flushPendingProgressText(state2, subagentId);\n        }' },
  { token: "function processStreamEvent(line, state2, subagentId) {", replacement: "// lcp-live-tokens: sum the per-step usage_statistics chunks into the per-subagent state\n// and publish the running total the way the external coding-agent path does. The guard\n// keeps the store's reported total monotonic; the final result envelope overwrites it.\nfunction recordLiveUsageStatistics(event, state2, subagentId) {\n  const stepTokens = event.total_tokens;\n  if (typeof stepTokens !== \"number\" || !Number.isFinite(stepTokens) || stepTokens <= 0) {\n    return;\n  }\n  state2.usageTokens += stepTokens;\n  const agent = store2.agents.get(subagentId);\n  if (agent && state2.usageTokens >= agent.totalTokens) {\n    updateSubagent(subagentId, { totalTokens: state2.usageTokens });\n  }\n}\nfunction processStreamEvent(line, state2, subagentId) {" },
], [
  { token: "    resultStats: null,\n    displayedToolCalls: new Set,", replacement: "    resultStats: null,\n    usageTokens: 0, // lcp-live-tokens\n    displayedToolCalls: new Set," },
  { token: '        if (event.message_type === "assistant_message" || event.message_type === "reasoning_message") {\n          handleTextChunk(event, state2, subagentId);\n        } else if (event.message_type !== "usage_statistics") {\n          flushPendingProgressText(state2, subagentId);\n        }', replacement: '        if (event.message_type === "assistant_message" || event.message_type === "reasoning_message") {\n          handleTextChunk(event, state2, subagentId);\n        } else if (event.message_type === "usage_statistics") { // lcp-live-tokens\n          recordLiveUsageStatistics(event, state2, subagentId);\n        } else {\n          flushPendingProgressText(state2, subagentId);\n        }' },
  { token: "function processStreamEvent(line, state2, subagentId, publishInit = true) {", replacement: "// lcp-live-tokens: sum the per-step usage_statistics chunks into the per-subagent state\n// and publish the running total the way the external coding-agent path does. The guard\n// keeps the store's reported total monotonic; the final result envelope overwrites it.\nfunction recordLiveUsageStatistics(event, state2, subagentId) {\n  const stepTokens = event.total_tokens;\n  if (typeof stepTokens !== \"number\" || !Number.isFinite(stepTokens) || stepTokens <= 0) {\n    return;\n  }\n  state2.usageTokens += stepTokens;\n  const agent = store.agents.get(subagentId);\n  if (agent && state2.usageTokens >= agent.totalTokens) {\n    updateSubagent(subagentId, { totalTokens: state2.usageTokens });\n  }\n}\nfunction processStreamEvent(line, state2, subagentId, publishInit = true) {" },
]), "running local subagents keep reporting no tokens until they finish");

// Listener close drains server work, but detached Bash groups still own referenced
// pipes. Reuse Bash's own TERM/KILL escalation; let Node drain writes naturally.
const stopBackgroundBash = exactOncePatch("lcp-stop-background-bash", [{
  token: `      close().then(() => {
        console.log(\`\nStopped App Server`,
  replacement: `      close().then(() => {
        for (const task of backgroundTasks?.values() ?? []) {
          if (!task.remote && task.status === "running") task.abortController?.abort(Symbol.for("lcp.listener.close"));
        }
        for (const shell of backgroundProcesses?.values() ?? []) {
          if (shell.foregroundBash === false && shell.status === "running") shell.terminate();
        }
        console.log(\`\nStopped App Server`,
}, {
  // Headless SIGINT interrupts the model turn cooperatively. Never apply
  // TaskStop's group SIGKILL deadline to the worker or its memory git child.
  token: `    aborted3 = true;
    termination = terminateSubagentProcessTree(`,
  replacement: `    aborted3 = true;
    if (options.signal?.reason === Symbol.for("lcp.listener.close")) {
      childProcess2.kill("SIGINT");
      return;
    }
    termination = terminateSubagentProcessTree(`,
}], "Background shells can delay App Server shutdown until systemd kills the server.");

// Recover backend runs left behind when the listener loses its turn lifecycle.
const abortOrphanedRun = exactOncePatch("lcp-abort-orphaned-run", [{
  token: `  if (params.command.run_id && (!hasCurrentTurn || params.command.run_id !== lifecycleSnapshot.runId)) {
    return false;
  }
  if (!hasCurrentTurn && !hasPendingApprovals) {
    return false;
  }`,
  replacement: `  if (hasCurrentTurn && params.command.run_id && params.command.run_id !== lifecycleSnapshot.runId) {
    return false;
  }
  if (!hasCurrentTurn && (params.command.run_id || !hasPendingApprovals)) {
    // lcp-abort-orphaned-run: require backend confirmation; scope "default" by agent_id so
    // another agent's default conversation can never be cancelled.
    try {
      const named = scope.conversation_id && scope.conversation_id !== "default";
      if (named) await resolvedDeps.cancelConversationRun(scope.conversation_id, params.command.run_id);
      else if (scope.agent_id && params.command.run_id) await resolvedDeps.cancelRun(scope.agent_id, params.command.run_id);
      else if (scope.agent_id) await resolvedDeps.cancelConversation(scope.agent_id, scope.conversation_id);
      else return false;
      return true;
    } catch {
      return false;
    }
  }`,
}], "orphaned backend runs cannot be aborted after the listener loses its turn");

const leanSubagentSites = [
  {
    "token": "    skills: parseSkills(getStringField(frontmatter, \"skills\")),",
    "replacement": "    disableSkills: getStringField(frontmatter, \"skills\") === \"none\",\n    harnessTools: getStringField(frontmatter, \"harnessTools\"),\n    skills: getStringField(frontmatter, \"skills\") === \"none\" ? [] : parseSkills(getStringField(frontmatter, \"skills\")),"
  },
  {
    "token": "    skills: hasFrontmatterField(frontmatter, \"skills\") ? parseSkills(getStringField(frontmatter, \"skills\")) : [...inherited.skills],",
    "replacement": "    disableSkills: hasFrontmatterField(frontmatter, \"skills\") ? getStringField(frontmatter, \"skills\") === \"none\" : inherited.disableSkills,\n    harnessTools: hasFrontmatterField(frontmatter, \"harnessTools\") ? getStringField(frontmatter, \"harnessTools\") : inherited.harnessTools,\n    skills: hasFrontmatterField(frontmatter, \"skills\") ? (getStringField(frontmatter, \"skills\") === \"none\" ? [] : parseSkills(getStringField(frontmatter, \"skills\"))) : [...inherited.skills],"
  },
  {
    "token": "    if (type === \"reflection\" || type === \"memory\") {\n      args.push(\"--no-skills\");\n    }",
    "replacement": "    if (type === \"reflection\" || type === \"memory\") {\n      args.push(\"--no-skills\");\n    } else if (config2.disableSkills) {\n      args.push(\"--no-skills\");\n    }"
  },
  {
    "token": "function resolveSubagentHarnessTools(type, config2, childDepth = getCurrentSubagentDepth() + 1) {",
    "replacement": "function resolveSubagentHarnessTools(type, config2, childDepth = getCurrentSubagentDepth() + 1) {\n  if (config2.harnessTools === \"none\") return [];"
  }
];
const leanSubagent = exactOncePatch("lcp-lean-subagent", releaseSites(
  leanSubagentSites,
  leanSubagentSites.map(site => mapSite(site, text => text.replace("config2.disableSkills", "config3.disableSkills"))),
), "lean subagent controls unavailable");

// lcp-subagent-model-settings: a custom subagent's frontmatter can set its context window,
// output limit and reasoning effort. The parent passes them in LETTA_SUBAGENT_MODEL_SETTINGS; the
// child applies them to its conversation once it exists, before the first turn.
const SUBAGENT_MODEL_SETTINGS_HELPERS = `
var SUBAGENT_MODEL_SETTINGS_ENV = "LETTA_SUBAGENT_MODEL_SETTINGS";
var SUBAGENT_REASONING_EFFORTS = ["none", "minimal", "low", "medium", "high", "xhigh"];
function unsetSubagentField(raw) {
  return raw === undefined || raw === "";
}
function isPositiveInteger(value) {
  return Number.isInteger(value) && value > 0;
}
function parseSubagentPositiveInt(frontmatter, field) {
  const raw = getStringField(frontmatter, field);
  if (unsetSubagentField(raw)) return undefined;
  const value = Number(raw);
  if (!isPositiveInteger(value)) throw new Error(field + " must be a positive integer, got " + JSON.stringify(raw));
  return value;
}
function parseSubagentReasoning(frontmatter) {
  const raw = getStringField(frontmatter, "reasoning");
  if (unsetSubagentField(raw)) return undefined;
  if (!SUBAGENT_REASONING_EFFORTS.includes(raw)) throw new Error("reasoning must be one of " + SUBAGENT_REASONING_EFFORTS.join(", ") + ", got " + JSON.stringify(raw));
  return raw;
}
// A profile/ handle resolves through the profile-provider binding, which treats max_tokens as a
// provider-bound default and drops a stored value, so an output limit would silently not apply.
function rejectProfileOutputLimit(frontmatter) {
  const model = getStringField(frontmatter, "model");
  if (typeof model !== "string" || !model.startsWith("profile/")) return;
  if (unsetSubagentField(getStringField(frontmatter, "maxOutputTokens"))) return;
  throw new Error("maxOutputTokens is not supported for profile/ models (" + model + "): the profile binding drops it");
}
function parseSubagentModelSettings(frontmatter) {
  rejectProfileOutputLimit(frontmatter);
  const settings = {
    context_window: parseSubagentPositiveInt(frontmatter, "contextWindow"),
    max_output_tokens: parseSubagentPositiveInt(frontmatter, "maxOutputTokens"),
    reasoning_effort: parseSubagentReasoning(frontmatter),
  };
  const present = Object.entries(settings).filter(([, value]) => value !== undefined);
  return present.length > 0 ? Object.fromEntries(present) : undefined;
}
function overlaySubagentModelSettings(frontmatter, inherited) {
  return parseSubagentModelSettings(frontmatter) ?? inherited.modelSettings;
}
// A local subagent child runs in its agent's "default" conversation (createSubagentConversation),
// so its settings go on that agent, which was created for this child alone.
async function applySubagentModelSettings(agentId, conversationId) {
  const json2 = process.env[SUBAGENT_MODEL_SETTINGS_ENV];
  delete process.env[SUBAGENT_MODEL_SETTINGS_ENV];
  if (!json2) return false;
  const settings = JSON.parse(json2);
  const target = conversationId === "default" ? subagentAgentTarget(agentId) : subagentConversationTarget(conversationId);
  const modelHandle = await target.modelHandle();
  if (!modelHandle) throw new Error("subagent model settings: no model handle for " + target.label);
  await target.update(modelHandle, settings, subagentContextOverride(settings));
  await applySubagentOutputLimit(target, modelHandle, settings.max_output_tokens);
  return true;
}
function subagentAgentTarget(agentId) {
  return {
    label: agentId,
    modelHandle: () => resolveAgentModelHandle(getBackend(), agentId),
    update: (handle, args, options) => updateAgentLLMConfig(agentId, handle, args, options),
    retrieve: () => getBackend().retrieveAgent(agentId),
    patch: (body) => getBackend().updateAgent(agentId, body),
  };
}
function subagentConversationTarget(conversationId) {
  return {
    label: conversationId,
    modelHandle: () => resolveConversationModelHandle(conversationId),
    update: (handle, args, options) => updateConversationLLMConfig(conversationId, handle, args, options),
    retrieve: () => getBackend().retrieveConversation(conversationId),
    patch: (body) => getBackend().updateConversation(conversationId, body),
  };
}
// updateConversationLLMConfig drops max_output_tokens on the local backend
// (maxTokensForUpdatePayload), but requests read model_settings.max_tokens. Merge it into the
// settings the first update just stored, so the reasoning effort and context window survive.
async function applySubagentOutputLimit(target, modelHandle, maxOutputTokens) {
  if (typeof maxOutputTokens !== "number") return;
  const current = await target.retrieve();
  const stored = isRecord2(current?.model_settings) ? current.model_settings : {};
  await target.patch({ model: modelHandle, model_settings: { ...stored, max_tokens: maxOutputTokens } });
}
function subagentContextOverride(settings) {
  return typeof settings.context_window === "number" ? { contextWindowOverride: settings.context_window } : undefined;
}
async function resolveConversationModelHandle(conversationId) {
  const conversation = await getBackend().retrieveConversation(conversationId);
  if (typeof conversation?.model === "string" && conversation.model.length > 0) return conversation.model;
  const agentId = conversation?.agent_id;
  return typeof agentId === "string" ? resolveAgentModelHandle(getBackend(), agentId) : null;
}
`;
const subagentModelSettings = exactOncePatch("lcp-subagent-model-settings", releaseSites([
  {
    token: '    launchProfile: parseLaunchProfile(getStringField(frontmatter, "launchProfile"))\n  };',
    replacement: '    launchProfile: parseLaunchProfile(getStringField(frontmatter, "launchProfile")),\n    modelSettings: parseSubagentModelSettings(frontmatter) // lcp-subagent-model-settings\n  };',
  },
  {
    token: '    launchProfile: hasFrontmatterField(frontmatter, "launchProfile") ? parseLaunchProfile(getStringField(frontmatter, "launchProfile")) : inherited.launchProfile',
    replacement: '    launchProfile: hasFrontmatterField(frontmatter, "launchProfile") ? parseLaunchProfile(getStringField(frontmatter, "launchProfile")) : inherited.launchProfile,\n    modelSettings: overlaySubagentModelSettings(frontmatter, inherited) // lcp-subagent-model-settings',
  },
  {
    token: '    delete childEnv[SUBAGENT_CLOUD_OPTIONS_ENV];\n    if (cloudOptions)\n      childEnv[SUBAGENT_CLOUD_OPTIONS_ENV] = JSON.stringify(cloudOptions);',
    replacement: '    delete childEnv[SUBAGENT_CLOUD_OPTIONS_ENV];\n    if (cloudOptions)\n      childEnv[SUBAGENT_CLOUD_OPTIONS_ENV] = JSON.stringify(cloudOptions);\n    delete childEnv[SUBAGENT_MODEL_SETTINGS_ENV];\n    if (config2.modelSettings)\n      childEnv[SUBAGENT_MODEL_SETTINGS_ENV] = JSON.stringify(config2.modelSettings); // lcp-subagent-model-settings',
  },
  // After lcp-conversation-turn-lock's acquire, which already follows HEADLESS_CONVERSATION_READY:
  // the settings land while this child holds the conversation, before its first turn.
  {
    token: '{ remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); // lcp-conversation-turn-lock\n  setConversationId(conversationId);',
    replacement: '{ remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); // lcp-conversation-turn-lock\n  await applySubagentModelSettings(agent.id, conversationId); // lcp-subagent-model-settings\n  setConversationId(conversationId);',
  },
  {
    token: "function takeSubagentCloudOptions() {",
    replacement: SUBAGENT_MODEL_SETTINGS_HELPERS + "function takeSubagentCloudOptions() {",
  },
], [
  {
    token: '    launchProfile,\n    sandbox: parseSandboxProfile(getStringField(frontmatter, "sandbox"), launchProfile)\n  };',
    replacement: '    launchProfile,\n    modelSettings: parseSubagentModelSettings(frontmatter), // lcp-subagent-model-settings\n    sandbox: parseSandboxProfile(getStringField(frontmatter, "sandbox"), launchProfile)\n  };',
  },
  {
    token: '    launchProfile: nextLaunchProfile,\n    sandbox: resolveOverlaySandbox(inherited, frontmatter, nextLaunchProfile)',
    replacement: '    launchProfile: nextLaunchProfile,\n    modelSettings: overlaySubagentModelSettings(frontmatter, inherited), // lcp-subagent-model-settings\n    sandbox: resolveOverlaySandbox(inherited, frontmatter, nextLaunchProfile)',
  },
  {
    token: '    delete childEnv[SUBAGENT_CLOUD_OPTIONS_ENV];\n    if (cloudOptions)\n      childEnv[SUBAGENT_CLOUD_OPTIONS_ENV] = JSON.stringify(cloudOptions);',
    replacement: '    delete childEnv[SUBAGENT_CLOUD_OPTIONS_ENV];\n    if (cloudOptions)\n      childEnv[SUBAGENT_CLOUD_OPTIONS_ENV] = JSON.stringify(cloudOptions);\n    delete childEnv[SUBAGENT_MODEL_SETTINGS_ENV];\n    if (config3.modelSettings)\n      childEnv[SUBAGENT_MODEL_SETTINGS_ENV] = JSON.stringify(config3.modelSettings); // lcp-subagent-model-settings',
  },
  // After lcp-conversation-turn-lock's acquire, which already follows HEADLESS_CONVERSATION_READY:
  // the settings land while this child holds the conversation, before its first turn.
  {
    token: '  markMilestone("HEADLESS_CONVERSATION_READY");\n  await globalThis.__lcpTurnLock.acquireForHeadless(backend3, agent2.id, conversationId, { remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); // lcp-conversation-turn-lock\n  setConversationId(conversationId);',
    replacement: '  markMilestone("HEADLESS_CONVERSATION_READY");\n  await globalThis.__lcpTurnLock.acquireForHeadless(backend3, agent2.id, conversationId, { remote: usesRemoteEnvironment, bidirectional: isBidirectionalMode }); // lcp-conversation-turn-lock\n  await applySubagentModelSettings(agent2.id, conversationId); // lcp-subagent-model-settings\n  setConversationId(conversationId);',
  },
  {
    token: "function takeSubagentCloudOptions() {",
    replacement: SUBAGENT_MODEL_SETTINGS_HELPERS + "function takeSubagentCloudOptions() {",
  },
]), "custom subagents cannot set their context window, output limit or reasoning effort");

// lcp-subagent-no-tools: `tools: none` gives a custom subagent zero tools. Stock parseTools maps an
// empty tool list to "all", and buildSubagentArgs only emits --tools for a non-empty list, so there
// was no way to ask for none. The child already honours `--tools ""`: its execution snapshot
// filters the built-in registry, external tools and mod tools by that empty allowlist.
const SUBAGENT_NO_TOOLS_HELPERS = `
function parseSubagentTools(frontmatter) {
  const raw = getStringField(frontmatter, "tools");
  return typeof raw === "string" && raw.trim().toLowerCase() === "none" ? [] : parseTools(raw);
}
function subagentToolsArgs(config3, extraTools) {
  if (!Array.isArray(config3.allowedTools)) return undefined;
  if (config3.allowedTools.length === 0) return ""; // lcp-subagent-no-tools: none at all
  return Array.from(new Set([...config3.allowedTools, ...extraTools ?? []])).join(",");
}
`;
const subagentNoTools = exactOncePatch("lcp-subagent-no-tools", releaseSites([
  {
    token: '    allowedTools: parseTools(getStringField(frontmatter, "tools")),',
    replacement: '    allowedTools: parseSubagentTools(frontmatter), // lcp-subagent-no-tools',
  },
  {
    token: '    allowedTools: hasFrontmatterField(frontmatter, "tools") ? parseTools(getStringField(frontmatter, "tools")) : cloneAllowedTools(inherited.allowedTools),',
    replacement: '    allowedTools: hasFrontmatterField(frontmatter, "tools") ? parseSubagentTools(frontmatter) : cloneAllowedTools(inherited.allowedTools), // lcp-subagent-no-tools',
  },
  {
    token: '  if (config2.allowedTools !== "all" && Array.isArray(config2.allowedTools) && config2.allowedTools.length > 0) {\n    const scopedTools = Array.from(new Set([...config2.allowedTools ?? [], ...options.extraTools ?? []]));\n    args.push("--tools", scopedTools.join(","));\n  }',
    replacement: '  const scopedToolsArg = subagentToolsArgs(config2, options.extraTools); // lcp-subagent-no-tools\n  if (scopedToolsArg !== undefined) {\n    args.push("--tools", scopedToolsArg);\n  }',
  },
  {
    token: "function cloneAllowedTools(allowedTools) {",
    replacement: SUBAGENT_NO_TOOLS_HELPERS + "function cloneAllowedTools(allowedTools) {",
  },
], [
  {
    token: '    allowedTools: parseTools(getStringField(frontmatter, "tools")),',
    replacement: '    allowedTools: parseSubagentTools(frontmatter), // lcp-subagent-no-tools',
  },
  {
    token: '    allowedTools: hasFrontmatterField(frontmatter, "tools") ? parseTools(getStringField(frontmatter, "tools")) : cloneAllowedTools(inherited.allowedTools),',
    replacement: '    allowedTools: hasFrontmatterField(frontmatter, "tools") ? parseSubagentTools(frontmatter) : cloneAllowedTools(inherited.allowedTools), // lcp-subagent-no-tools',
  },
  {
    token: '  if (!config3.fork && config3.allowedTools !== "all" && Array.isArray(config3.allowedTools) && config3.allowedTools.length > 0) {\n    const scopedTools = Array.from(new Set([...config3.allowedTools ?? [], ...options.extraTools ?? []]));\n    args.push("--tools", scopedTools.join(","));\n  }',
    replacement: '  const scopedToolsArg = subagentToolsArgs(config3, options.extraTools); // lcp-subagent-no-tools\n  if ((!config3.fork || scopedToolsArg === "") && scopedToolsArg !== undefined) {\n    args.push("--tools", scopedToolsArg);\n  }',
  },
  {
    token: "function cloneAllowedTools(allowedTools) {",
    replacement: SUBAGENT_NO_TOOLS_HELPERS + "function cloneAllowedTools(allowedTools) {",
  },
]), "a custom subagent cannot be given zero tools; tools: none falls back to every tool");

// The deployed async collector takes a revision snapshot and accepts an AbortSignal.
// The older synchronous collector reads HEAD and skips unreadable files. Preserve each
// collector's own gitOutput fallback whenever the batch cannot supply an exact result.
const MEMORY_BATCHED_READ_LOOP_PATTERN =
  /  for \(const relativePath of paths\) \{\n {4}const shouldRead = ([^\n]+);\n/g;
const ASYNC_MEMORY_HEAD = "async function collectCommittedMemoryFiles(memoryDir, signal) {\n";
const ASYNC_MEMORY_SHOW = 'await gitOutput(memoryDir, ["show", `${revision}:${relativePath}`], signal)';
const SYNC_MEMORY_HEAD = "function collectCommittedMemoryFiles(memoryDir) {\n";
const SYNC_MEMORY_SHOW = 'gitOutput(memoryDir, ["show", `HEAD:${relativePath}`])';

// Injected together. Git describes byte lengths, so find the next header before decoding text.
function __lcpBatchRecord(out, start) {
  const eol = out.indexOf(10, start);
  if (eol < 0) return null;
  const line = out.toString("latin1", start, eol);
  const offset = eol + 1;
  if (line.endsWith(" missing") || line.endsWith(" ambiguous")) return { next: offset };
  const header = /^[0-9a-f]{40,64} (\w+) (\d+)$/.exec(line);
  if (!header) return null;
  const size = Number(header[2]);
  const end = offset + size;
  if (out[end] !== 10) return null;
  const next = end + 1;
  const limit = 1024 ** 2;
  if (header[1] !== "blob" || size > limit) return { next };
  const value = out.toString("utf8", offset, end);
  return Buffer.byteLength(value) <= limit ? { next, value } : { next };
}

function __lcpReadBatch(out, paths) {
  const blobs = new Map();
  let offset = 0;
  for (const path of paths) {
    const record = __lcpBatchRecord(out, offset);
    if (!record) return new Map();
    if (record.value !== undefined) blobs.set(path, record.value);
    offset = record.next;
  }
  return offset === out.length ? blobs : new Map();
}

function __lcpBatchInput(paths, revision) {
  // A path with LF cannot be represented in the line-delimited request.
  if (paths.some(path => path.includes("\n"))) return "";
  return paths.map(path => revision + ":" + path + "\n").join("");
}

async function __lcpBatchCommittedBlobs(memoryDir, paths, revision, signal) {
  signal?.throwIfAborted();
  const input = __lcpBatchInput(paths, revision);
  if (!input) return new Map();
  try {
    const { execFile } = await import("node:child_process");
    const out = await new Promise((resolve, reject) => {
      const child = execFile("git", ["--git-dir=.git", "cat-file", "--batch"], {
        cwd: memoryDir, timeout: 5000, signal, windowsHide: true, encoding: "buffer", maxBuffer: 32 * 1024 ** 2,
      }, (error, bytes) => error ? reject(error) : resolve(bytes));
      child.stdin.on("error", reject);
      child.stdin.end(input);
    });
    signal?.throwIfAborted();
    return __lcpReadBatch(out, paths);
  } catch {
    signal?.throwIfAborted();
    return new Map();
  }
}

function syncMemoryBatch(memoryDir, paths) {
  const input = __lcpBatchInput(paths, "HEAD");
  if (!input) return new Map();
  try {
    const out = __lcpExecSync("git", ["cat-file", "--batch"], {
      cwd: memoryDir,
      input,
      stdio: ["pipe", "pipe", "ignore"],
      maxBuffer: 32 * 1024 ** 2,
    });
    return __lcpReadBatch(out, paths);
  } catch {
    return new Map();
  }
}

// The sync collector uses a minified exec binding. Never emit an incomplete helper if it drifts.
function memoryBatchVariant(source) {
  if (source.includes(ASYNC_MEMORY_HEAD)) {
    return {
      head: ASYNC_MEMORY_HEAD,
      show: ASYNC_MEMORY_SHOW,
      indent: "    ",
      batch: __lcpBatchCommittedBlobs.toString(),
      call: "await __lcpBatchCommittedBlobs(memoryDir, paths.filter(__lcpShouldRead), revision, signal)",
      check: "    signal?.throwIfAborted();\n",
    };
  }
  const exec = matchOnce(source, /function gitOutput\(memoryDir, args\) \{\n {2}return (execFileSync\d*)\("git", args, \{/g);
  if (!exec) return null;
  return {
    head: SYNC_MEMORY_HEAD,
    show: SYNC_MEMORY_SHOW,
    indent: "      ",
    batch: syncMemoryBatch.toString().replace("syncMemoryBatch", "__lcpBatchCommittedBlobs").replace("__lcpExecSync", exec[1]),
    call: "__lcpBatchCommittedBlobs(memoryDir, paths.filter(__lcpShouldRead))",
    check: "",
  };
}

function memoryBatchAnchors(source) {
  const variant = memoryBatchVariant(source);
  const loop = matchOnce(source, MEMORY_BATCHED_READ_LOOP_PATTERN);
  if (!variant || !loop) return null;
  const read = variant.indent + "const raw = " + variant.show + ";\n";
  if (![variant.head, read].every(token => countOccurrences(source, token) === 1)) return null;
  return { ...variant, read, site: loop[0], predicate: loop[1] };
}

function memoryBatchedRead(state) {
  const anchors = memoryBatchAnchors(state.patched);
  if (!anchors) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write("[letta-code-patch] WARN: lcp-memory-batched-read anchors drifted; retaining per-file reads\n");
    return;
  }
  const { head, read, show, site, predicate, batch, call, check } = anchors;
  const helpers = [__lcpBatchRecord, __lcpReadBatch, __lcpBatchInput].map(fn => fn.toString());
  state.patched = state.patched
    .replace(head, () => [...helpers, batch, head].join("\n"))
    .replace(site, () =>
      "  const __lcpShouldRead = (relativePath) => " + predicate + "; // lcp-memory-batched-read\n" +
      "  const __lcpBlobs = " + call + ";\n" +
      "  for (const relativePath of paths) {\n" + check +
      "    const shouldRead = __lcpShouldRead(relativePath);\n")
    .replace(read, () => read.replace(show, "__lcpBlobs.get(relativePath) ?? " + show));
  state.appliedPatches += 1;
}

// lcp-cron-placement (runtime-host-v1 RH-3b): letta-code's scheduler fires cron occurrences on its
// own, so under a core node an occurrence could run on a node that no longer holds its agent, or
// while the agent moves. The patched createCronFire asks the host's cron fence before it queues an
// occurrence (`admit`) and before the occurrence starts a turn (`start`), and settles it when its
// turn ends or it leaves the queue: that settle is the scheduler's acknowledgement the host's
// quiesce waits for. A refused occurrence is skipped, never caught up (RH-3b.5). With no fence
// announced in the backend directory no core governs it, and every occurrence is admitted.
//
// The fence runs only inside letta.js: like the turn-lock helper it is kept here as source text
// (one class in one function), injected into the bundle, and evaluated by the tests. It must stay
// self-contained, and contain no backtick.
//
// Settles are retried until the host answers `ok`: an occurrence the host counts in flight and
// never hears settled would keep a move's quiesce busy. An admit whose answer was lost may have
// been registered by the host, so it stays skipped here and is settled (compensated) as well.
export const CRON_FENCE_SOURCE = String.raw`function cronFence(env, builtins) {
  const fs = builtins("node:fs");
  const path = builtins("node:path");
  const net = builtins("node:net");
  const { BAKEN_SCRATCH_CRON_SESSION: session = builtins("node:crypto").randomUUID() } = env;
  const missing = env.BAKEN_SCRATCH_CRON_SESSION === undefined ? null : "unavailable";
  const ADMIT = Object.freeze({ decision: "admit" });
  const UNAVAILABLE = Object.freeze({ decision: "skip", reason: "placement_unavailable" });
  const REASONS = new Set(["not_holder", "moving", "placement_unavailable"]);

  // The host's announcement and the socket to it. null: no core governs this backend.
  class Host {
    find() {
      if (missing && !/^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(session)) return missing;
      const dir = env.LETTA_LOCAL_BACKEND_DIR;
      if (typeof dir !== "string" || !path.isAbsolute(dir)) return missing;
      const value = this.read(path.join(dir, ".baken-cron-fence.json"));
      if (value === null || value === "unavailable") return value ?? missing;
      if (!Number.isInteger(value.pid) || value.pid <= 0) return "unavailable";
      return this.alive(value.pid) ? this.endpoint(value) : missing;
    }

    // null only for a missing file. Anything that is not a JSON object, JSON null included,
    // is a broken announcement and fails closed.
    read(file) {
      let value;
      try {
        value = JSON.parse(fs.readFileSync(file, "utf8"));
      } catch (error) {
        return error?.code === "ENOENT" ? null : "unavailable";
      }
      return value !== null && typeof value === "object" && !Array.isArray(value) ? value : "unavailable";
    }

    endpoint(value) {
      const port = Number.isInteger(value.port) && value.port > 0 && value.port < 65536;
      const token = typeof value.token === "string" && value.token.length >= 16;
      return value.v === 1 && port && token ? { port: value.port, token: value.token } : "unavailable";
    }

    alive(pid) {
      try {
        process.kill(pid, 0);
        return true;
      } catch (error) {
        return error?.code === "EPERM";
      }
    }

    // One JSON line out, one in; null for any failure, no answer within 2 s included.
    send(fence, request) {
      if (fence === null || fence === "unavailable") return Promise.resolve(null);
      return new Promise((resolve) => {
        let buffer = "";
        const socket = net.createConnection({ host: "127.0.0.1", port: fence.port });
        const finish = (value) => {
          socket.destroy();
          resolve(value);
        };
        const line = JSON.stringify({ op: "cron_fence_v1", ...request, token: fence.token, session }) + "\n";
        socket.setEncoding("utf8");
        socket.setTimeout(2000, () => finish(null));
        socket.on("connect", () => socket.write(line));
        socket.on("data", (chunk) => {
          buffer += chunk;
          const end = buffer.indexOf("\n");
          if (end >= 0 || buffer.length > 4096) finish(end >= 0 ? this.parse(buffer.slice(0, end)) : null);
        });
        socket.on("error", () => finish(null));
        socket.on("end", () => finish(null));
      });
    }

    parse(line) {
      try { return JSON.parse(line); }
      catch { return null; }
    }
  }

  // Occurrences this App Server holds admitted, and settles the host has not acknowledged yet.
  class CronFence {
    host = new Host();
    admitted = new Map();
    unsettled = new Map();
    retry = null;
    flushing = Promise.resolve();

    answerOf(reply) {
      if (reply?.decision === "admit") return ADMIT;
      return reply?.decision === "skip" && REASONS.has(reply.reason) ? { decision: "skip", reason: reply.reason } : UNAVAILABLE;
    }

    async ask(action, agentId, ids) {
      const agent = agentId ?? this.admitted.get(ids[0]);
      const fence = this.host.find();
      if (fence === null) return ADMIT;
      const prior = ids.filter((id) => this.admitted.has(id)).map((id) => [id, this.admitted.get(id)]);
      const reply = await this.host.send(fence, { action, agent_id: agent, occurrence_ids: ids });
      const answer = this.answerOf(reply);
      ids.forEach((id) => this.admitted.delete(id));
      if (answer === ADMIT) ids.forEach((id) => this.admitted.set(id, agent));
      // No answer: the host may hold the occurrence in flight. Record compensation now and flush in the background.
      if (reply === null) {
        const compensate = fence === "unavailable" ? prior : ids.map((id) => [id, agent]);
        if (compensate.length) this.pendEntries(compensate);
      }
      return answer;
    }

    // The occurrences are over here. Each stays pending until the host acknowledges it.
    async settle(ids) {
      const known = ids.filter((id) => this.admitted.has(id));
      for (const id of known) {
        this.unsettled.set(id, this.admitted.get(id));
        this.admitted.delete(id);
      }
      await this.flush();
    }

    // Fire-and-forget form for the scheduler's synchronous hooks. A failed send never loses the
    // occurrence: it stays in unsettled and the retry timer sends it again.
    release(ids) {
      this.settle(ids).catch(() => this.scheduleRetry());
    }

    pendEntries(entries) {
      for (const [id, agent] of entries) this.unsettled.set(id, agent);
      this.flush();
    }

    // Serialized, so a retry and a new settle never send the same occurrence twice at once. A
    // failed round leaves the queue usable and the occurrences pending.
    flush() {
      this.flushing = this.flushing.then(() => this.sendPending()).catch(() => this.scheduleRetry());
      return this.flushing;
    }

    async sendPending() {
      const fence = this.unsettled.size ? this.host.find() : null;
      if (fence === null) return this.unsettled.clear();
      for (const [agent, list] of this.byAgent()) {
        for (const batch of this.batches(list)) {
          const reply = await this.host.send(fence, { action: "settle", agent_id: agent, occurrence_ids: batch });
          if (reply?.decision === "ok") batch.forEach((id) => this.unsettled.delete(id));
        }
      }
      this.scheduleRetry();
    }

    // RH-3b.2: at most 256 ids and 64 KiB per request line. Batches stay well inside both.
    batches(list) {
      const out = [{ ids: [], bytes: 0 }];
      for (const id of list) {
        const size = Buffer.byteLength(JSON.stringify(id)) + 1;
        if (!this.fits(out.at(-1), size)) out.push({ ids: [], bytes: 0 });
        out.at(-1).ids.push(id);
        out.at(-1).bytes += size;
      }
      return out.map((batch) => batch.ids).filter((ids) => ids.length);
    }

    fits(batch, size) {
      return batch.ids.length < 256 && batch.bytes + size <= 48 * 1024;
    }

    byAgent() {
      const groups = new Map();
      for (const [id, agent] of this.unsettled) groups.set(agent, [...(groups.get(agent) ?? []), id]);
      return groups;
    }

    scheduleRetry() {
      if (!this.unsettled.size || this.retry) return;
      this.retry = setTimeout(() => {
        this.retry = null;
        this.release([]);
      }, 1000);
      this.retry.unref?.();
    }

    // A started occurrence is over when its turn is. The pump settles a turn it dispatched; this
    // also settles one consumed into a turn that was already running.
    watch(ids, live) {
      const timer = setInterval(() => {
        if (live()) return;
        clearInterval(timer);
        this.release(ids);
      }, 250);
      timer.unref?.();
    }
  }
  return new CronFence();
}
`;

const CRON_PLACEMENT_MARK = "// lcp-cron-placement";

const CRON_PLACEMENT_HELPER = `
${CRON_PLACEMENT_MARK}: the host's cron fence (runtime-host-v1 RH-3b).
globalThis.__lcpCronFence ??= (() => {
  const getBuiltin = typeof process.getBuiltinModule === "function" ? process.getBuiltinModule : null;
  if (!getBuiltin) {
    process.stderr.write("[lcp-cron-placement] WARN: process.getBuiltinModule unavailable; every cron occurrence is skipped\\n");
    const refuse = { decision: "skip", reason: "placement_unavailable" };
    return { session: "none", ask: async () => refuse, settle: async () => {}, release: () => {}, watch: () => {} };
  }
  return (${CRON_FENCE_SOURCE})(process.env, getBuiltin);
})();
`;

// Each site is matched exactly once in the pinned 0.34.98 bundle. A site is written as one hunk:
// " " keeps an anchor line, "-" removes it and "+" adds a line. The token is the kept and removed
// lines, the replacement the kept and added ones, so no anchor line is written twice.
function hunk(text) {
  const rows = text.replace(/^\n/, "").replace(/\n$/, "").split("\n");
  const pick = (keep) => rows.filter((row) => keep.includes(row[0])).map((row) => row.slice(1)).join("\n") + "\n";
  return { token: pick(" -"), replacement: pick(" +") };
}
const CRON_PLACEMENT_SITES = [
  // Ask the fence for every row before it is claimed. A refused row is skipped and recorded; a
  // refused replay is dropped from the occurrence journal.
  hunk(`
 function createCronFire(options) {
   const { log: log3 } = options;
+  ${CRON_PLACEMENT_MARK}: ask the fence for every row before it is claimed.
+  async function __lcpCronFenced(rows, replay) {
+    const kept = [];
+    try {
+      for (const row of rows) {
+        const answer = options.fence ? await options.fence.ask("admit", row.agentId, [row.id]) : { decision: "admit" };
+        if (answer.decision === "admit") {
+          kept.push(row);
+          continue;
+        }
+        await options.fenceSkipped?.(row, answer.reason);
+        if (replay)
+          await log3?.drop([row.id]);
+      }
+      return kept;
+    } catch (error65) {
+      if (kept.length)
+        options.fence?.release(kept.map((row) => row.id));
+      throw error65;
+    }
+  }
`),
  // Fence before queueing; an admitted row the claim did not take is over at once.
  hunk(`
-  function submit2(rows, replay = false) {
+  async function submit2(rows, replay = false) {
     if (!rows.length)
-      return Promise.resolve(new Set);
+      return new Set;
+    rows = await __lcpCronFenced(rows, replay);
+    if (!rows.length)
+      return new Set;
     const result3 = new Promise((resolve49, reject2) => pending4.push({ rows, replay, resolve: resolve49, reject: reject2 }));
     kick();
-    return result3;
+    return result3.then((ok) => {
+      options.fence?.release(rows.filter((row) => !ok.has(row.id)).map((row) => row.id));
+      return ok;
+    }, (error65) => {
+      options.fence?.release(rows.map((row) => row.id));
+      throw error65;
+    });
`),
  // A released, cancelled, dispatched or withdrawn occurrence is over: the scheduler's acknowledgement.
  hunk(`
   function release(ids) {
     for (const id of ids) {
       if (!settled.has(id))
         queued2.delete(id);
     }
+    options.fence?.release(ids);
`),
  hunk(`
     cancel(ids) {
-      return settle3(ids, () => log3?.drop(ids));
+      return settle3(ids, () => log3?.drop(ids)).finally(() => options.fence?.release(ids));
`),
  hunk(`
     afterDispatch(ids) {
       const batch = ids.map((id) => [id, queued2.get(id)]);
       return () => {
+        options.fence?.release(ids);
`),
  // Ask again before the turn starts: the agent may have moved since the occurrence was queued.
  hunk(`
-    started(ids, turn) {
+    async started(ids, turn) {
+      const agentId = turn?.runtime?.agentId ?? turn?.message?.agentId;
+      const answer = options.fence ? await options.fence.ask("start", agentId, ids) : { decision: "admit" };
+      if (answer.decision !== "admit") {
+        await options.fenceRefusedStart?.(ids, answer.reason);
+        await log3?.drop(ids);
+        release(ids);
+        throw new Error("Cron occurrence skipped: " + answer.reason);
+      }
-      return settle3(ids, () => {
+      await settle3(ids, () => {
         if (options.canStart?.(turn) === false)
           throw new Error("Cron occurrence turn lease changed");
         return log3?.started(ids, turn);
       });
+      options.fence?.watch(ids, () => turn.runtime.turnLifecycle.isCurrent(turn.lease));
     },
`),
  // The scheduler's fire options: the fence and how a refusal is recorded.
  hunk(`
   const listener = getActiveRuntime();
   const queueItems = new Map;
   const fire = createCronFire({
+    fence: globalThis.__lcpCronFence,
+    fenceSkipped: (row, reason) => __lcpCronSkip(row.taskId, row, reason),
+    async fenceRefusedStart(ids, reason) {
+      for (const id of ids) {
+        const at = id.indexOf("@");
+        if (at > 0) {
+          const suffix = id.slice(at + 1);
+          const manual = suffix.startsWith("manual:");
+          await __lcpCronSkip(id.slice(0, at), { id, trigger: manual ? "manual" : "automatic", at: manual ? undefined : suffix }, reason);
+        }
+      }
+    },
`),
  hunk(`
     withdraw(row) {
       const item = queueItems.get(row.id);
       item?.queue.withdrawItem(item.id);
       queueItems.delete(row.id);
+      globalThis.__lcpCronFence?.release([row.id]);
`),
  // RH-3b.5: a fenced occurrence is skipped and recorded; an automatic one-shot ends missed.
  hunk(`
+${CRON_PLACEMENT_MARK}: record a fenced occurrence as skipped (RH-3b.5).
+async function __lcpCronSkip(taskId, row, reason) {
+  try {
+    const task = await getTask(taskId);
+    const scheduledFor = row.at ?? task?.scheduled_for;
+    const oneShot = task && !task.recurring && row.trigger !== "manual" && task.status === "active" && (!row.at || task.scheduled_for === row.at);
+    if (oneShot) await updateTask(taskId, (t2) => {
+      const now2 = new Date().toISOString();
+      t2.status = "missed";
+      t2.missed_at = now2;
+      t2.last_run_at = now2;
+      t2.last_run_outcome = "missed";
+      t2.last_run_reason = reason;
+      t2.last_run_error = null;
+      t2.last_missed_at = t2.scheduled_for;
+      t2.missed_count++;
+    }, (t2) => !t2.recurring && t2.status === "active" && t2.scheduled_for === scheduledFor);
+    await appendCronRunLog(getCronRunLogPath(taskId), {
+      ts: Date.now(),
+      jobId: taskId,
+      action: "finished",
+      status: "skipped",
+      outcome: "skipped",
+      reason,
+      queueItemId: row.id,
+      agentId: row.agentId ?? task?.agent_id,
+      conversationId: row.conversationId ?? task?.conversation_id,
+      scheduledFor: task?.scheduled_for ?? undefined
+    });
+  } catch (error65) {
+    debugWarn("Cron", "Error recording a skipped occurrence of task " + taskId + ":", error65 instanceof Error ? error65.message : error65);
+  }
+}
 async function handleMissedOneShot(task, now2) {
`),
];

function cronPlacement(state) {
  if (state.patched.includes(CRON_PLACEMENT_MARK)) return;
  const sites = isRelease145(state.patched) ? CRON_PLACEMENT_SITES.map(site => mapSite(site, s => s.replaceAll("resolve49", "resolve59"))) : CRON_PLACEMENT_SITES;
  const counts = sites.map(({ token }) => countOccurrences(state.patched, token));
  if (counts.some((count) => count !== 1)) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(
      `[letta-code-patch] WARN: lcp-cron-placement anchors matched ${counts.join(",")} (expected 1 each) in ${state.path} — ` +
      `running without it; scheduled cron turns ignore agent placement\n`,
    );
    return;
  }
  for (const { token, replacement } of sites) state.patched = state.patched.replace(token, () => replacement);
  state.patched = injectHelperAfterShebang(state.patched, CRON_PLACEMENT_HELPER);
  state.appliedPatches += 1;
}

// Weak ownership ensures old correlations cannot leak into the next lease.
const turnIdentity = exactOncePatch("lcp-turn-identity", [{
  token: 'function buildLoopStatus(runtime, params) {',
  replacement: `var authorityTurnInputs = new WeakMap;
function authorityTurnIdentity(lease) {
  return lease ? { turn_id: lease.id, client_message_ids: authorityTurnInputs.get(lease)?.() ?? [] } : {};
}
function buildLoopStatus(runtime, params) {`,
}, {
  token: '    ...buildTurnCorrelationSnapshot(listener, scopedAgentId, scopedConversationId),',
  replacement: `    ...buildTurnCorrelationSnapshot(listener, scopedAgentId, scopedConversationId),
    ...authorityTurnIdentity(conversationRuntime?.turnLifecycle.currentLease),`,
}, {
  token: `    throw new Error("Cannot continue a turn with a stale lifecycle lease");
  const turnAbortSignal = turnLease.signal;`,
  replacement: `    throw new Error("Cannot continue a turn with a stale lifecycle lease");
  authorityTurnInputs.set(turnLease, turnCorrelation.resolveClientMessageIds);
  const turnAbortSignal = turnLease.signal;`,
}, {
  token: '    type: "turn_finished",\n    turn_id: options.turnId,',
  replacement: `    type: "turn_finished",
    ...authorityTurnIdentity(lease),`,
}], "loop and terminal messages do not expose a common turn identity");

const conditionalTurnAbort = exactOncePatch("lcp-conditional-turn-abort", [{
  token: 'async function handleAbortMessageInput(listener, params, deps = {}) {',
  replacement: `const staleTurnCommands = new WeakSet();
async function handleAbortMessageInput(listener, params, deps = {}) {`,
}, {
  token: '              aborted: aborted3,',
  replacement: `              aborted: aborted3,
              ...(staleTurnCommands.delete(parsed) ? { reason: "stale_turn" } : {}),`,
}, {
  token: '  return hasRequestId && hasRunId;',
  replacement: `  const hasTurnId = candidate.turn_id === undefined || (typeof candidate.turn_id === "string" && candidate.turn_id.length > 0);
  return hasRequestId && hasRunId && hasTurnId;`,
}, {
  token: `  const hasCurrentTurn = lifecycleSnapshot.kind === "active" || lifecycleSnapshot.kind === "cancelling" && scopedRuntime.turnLifecycle.currentLease?.id === lifecycleSnapshot.lease.id;`,
  replacement: `  const hasCurrentTurn = lifecycleSnapshot.kind === "active" || lifecycleSnapshot.kind === "cancelling" && scopedRuntime.turnLifecycle.currentLease?.id === lifecycleSnapshot.lease.id;
  if (params.command.turn_id !== undefined) {
    if (!hasCurrentTurn || scopedRuntime.turnLifecycle.currentLease?.id !== params.command.turn_id) {
      staleTurnCommands.add(params.command);
      return false;
    }
    if (lifecycleSnapshot.kind === "cancelling") return true;
  } else {`,
}, {
  token: '  const cancellation = scopedRuntime.turnLifecycle.requestCancellation({',
  replacement: `  }
  const cancellation = scopedRuntime.turnLifecycle.requestCancellation({`,

}, {
  token: '  const cancelRunId = interruptedRunId ?? params.command.run_id ?? null;',
  replacement: '  const cancelRunId = interruptedRunId ?? (params.command.turn_id === undefined ? params.command.run_id : null) ?? null;',
}], "turn-scoped abort is unavailable");

// Cron prompts are process-owned; an absent subscriber only prevents delivery of events.
const detachedCronTurn = exactOncePatch("lcp-detached-cron-turn", [{
  token: 'function resolveQueuePumpTransport(runtime, socket) {\n  const first = runtime.queueRuntime.peekReady()[0];',
  replacement: `function resolveQueuePumpTransport(runtime, socket) {
  const first = runtime.queueRuntime.peekReady()[0];
  if (first?.kind === "cron_prompt" && runtime.queueRuntime.peekReady().every(item => item.source !== "user")) {
    return getOrCreateProcessTransport(runtime.listener);
  }`,
}], "cron work cannot drain with no connected client");

const turnOutcome = exactOncePatch("lcp-turn-outcome", [{
  token: 'function buildLoopStatus(runtime, params) {',
  replacement: `import * as authorityFs from "node:fs";
import * as authorityPath from "node:path";
var authorityProcessId = crypto.randomUUID();
function authorityOutcomePath(listener) {
  const ledger = listener.acceptedInputDispositionLedger;
  const path = ledger?.persistentPath ?? inputDispositionPersistentPath(getServerUrl());
  return authorityPath.join(authorityPath.dirname(path), "turn-outcomes-v1.json");
}
function authorityReadOutcomes(path) {
  try {
    if (authorityFs.statSync(path).size > 2097152) throw new Error("oversize outcome ledger");
    const rows = JSON.parse(authorityFs.readFileSync(path, "utf8"));
    if (!Array.isArray(rows) || !rows.every(row => row && typeof row.turn_id === "string" &&
        typeof row.scope === "string" && typeof row.process === "string" &&
        Array.isArray(row.client_message_ids) && row.client_message_ids.every(id => typeof id === "string") &&
        (row.stop_reason === undefined || typeof row.stop_reason === "string"))) throw new Error("invalid outcome ledger");
    return rows;
  } catch (error) {
    if (error.code === "ENOENT") return [];
    throw error;
  }
}
var authorityFailedWrites = new WeakSet;
function authorityRecordOutcome(runtime, lease, stopReason) {
  if (authorityFailedWrites.has(lease)) return;
  let temp;
  try {
    const path = authorityOutcomePath(runtime.listener);
    const rows = authorityReadOutcomes(path).filter(row => row.turn_id !== lease.id);
    const identity = authorityTurnIdentity(lease);
    rows.push({ ...identity, scope: runtime.key, process: authorityProcessId, stop_reason: stopReason });
    const retained = rows.slice(-512);
    while (Buffer.byteLength(JSON.stringify(retained)) > 2097152 && retained.length > 1) retained.shift();
    const wire = JSON.stringify(retained);
    if (Buffer.byteLength(wire) > 2097152) throw new Error("oversize outcome");
    authorityFs.mkdirSync(authorityPath.dirname(path), { recursive: true, mode: 448 });
    temp = path + ".tmp-" + authorityProcessId;
    authorityFs.writeFileSync(temp, wire, { mode: 384, flush: true });
    authorityFs.renameSync(temp, path);
  } catch (error) {
    authorityFailedWrites.add(lease);
    if (temp) try { authorityFs.unlinkSync(temp); } catch {}
    console.error("[lcp-turn-outcome] outcome write failed:", error.message);
  }
}
function authorityLookupOutcome(listener, command) {
  const scope = command.runtime;
  const key = getConversationRuntimeKey(scope.agent_id, scope.conversation_id);
  const unknown = { status: "unknown" };
  try {
    const records = authorityReadOutcomes(authorityOutcomePath(listener)).filter(row => row.scope === key &&
      (command.turn_id !== undefined ? row.turn_id === command.turn_id : row.client_message_ids.includes(command.client_message_id)));
    if (records.length !== 1) return unknown;
    const row = records[0];
    const lease = getConversationRuntime(listener, scope.agent_id, scope.conversation_id)?.turnLifecycle.currentLease;
    if (lease?.id === row.turn_id && authorityFailedWrites.has(lease)) return unknown;
    if (row.stop_reason !== undefined) return { status: "finished", turn_id: row.turn_id, stop_reason: row.stop_reason };
    if (lease?.id === row.turn_id && row.process === authorityProcessId) return { status: "running", turn_id: row.turn_id };
  } catch (error) {
    console.error("[lcp-turn-outcome] outcome read failed:", error.message);
  }
  return unknown;
}
function buildLoopStatus(runtime, params) {`,
}, {
  token: '  authorityTurnInputs.set(turnLease, turnCorrelation.resolveClientMessageIds);',
  replacement: `  authorityTurnInputs.set(turnLease, turnCorrelation.resolveClientMessageIds);
  authorityRecordOutcome(runtime, turnLease);`,
}, {
  token: `        clientMessageIds.add(clientMessageId);
      }
    },
    observeRun(runId) {`,
  replacement: `        clientMessageIds.add(clientMessageId);
      }
      const lease = runtime.turnLifecycle.currentLease;
      if (lease && authorityTurnInputs.get(lease) === this.resolveClientMessageIds) authorityRecordOutcome(runtime, lease);
    },
    observeRun(runId) {`,
}, {
  token: '  if (mayEmit && options.socket && turnFinishedMessage && preparedTurnFinished && !options.teleportHandoff) {',
  replacement: `  if (!options.teleportHandoff && transition.interruptionCause !== "transport") authorityRecordOutcome(runtime, lease, options.stopReason);
  if (mayEmit && options.socket && turnFinishedMessage && preparedTurnFinished && !options.teleportHandoff) {`,
}, {
  token: '  return c.type === "sync" && isRuntimeScope(c.runtime)',
  replacement: `  if (c.type === "turn_outcome") {
    const valid = value => typeof value === "string" && value.length > 0 && value.length <= 4096;
    return isRuntimeScope(c.runtime) && valid(c.request_id) &&
      (valid(c.turn_id) && c.client_message_id === undefined || valid(c.client_message_id) && c.turn_id === undefined);
  }
  return c.type === "sync" && isRuntimeScope(c.runtime)`,
}, {
  token: '      if (parsed.type === "sync") {',
  replacement: `      if (parsed.type === "turn_outcome") {
        const key = getConversationRuntimeKey(parsed.runtime.agent_id, parsed.runtime.conversation_id);
        const allowed = runtime === getActiveRuntime() && !runtime.intentionallyClosed && runtime.connections.get(connectionId)?.subscriptions.has(key);
        safeSocketSend2(socket, { type: "turn_outcome_response", request_id: parsed.request_id, runtime: parsed.runtime,
          ...(allowed ? authorityLookupOutcome(runtime, parsed) : { status: "unknown" }) }, "turn_outcome_response", "turn_outcome");
        return;
      }
      if (parsed.type === "sync") {`,
}], "read-only turn outcome lookup is unavailable");

function turnAuthorityCapability(state) {
  if (!state.patched.includes("function authorityLookupOutcome(listener, command)") ||
      !state.patched.includes("currentLease?.id !== params.command.turn_id")) {
    state.skippedPatches++;
    if (state.warn) process.stderr.write("[letta-code-patch] WARN: lcp-turn-authority-capability requires identity, abort and outcome patches\n");
    return;
  }
  exactOncePatch("lcp-turn-authority-capability", [{
    token: '    protocol_version: APP_SERVER_PROTOCOL_VERSION,\n    capabilities: {',
    replacement: `    protocol_version: APP_SERVER_PROTOCOL_VERSION,
    capabilities: {
      turn_authority_v1: true,`,
  }], "turn authority support is not advertised")(state);
}

// The local executor does not give its adapter a constructor signal. Tie the request (and
// any provider backoff) to this turn's stream controller instead of shared adapter state.
const PROVIDER_EXECUTE = `  async execute(input2) {
    const providerInput = buildProviderTurnInput(input2);
    const events = await this.adapter.stream(providerInput);
    return createProviderLettaStream(events, estimateProviderContextTokens(providerInput));
  }`;

function providerAbort(state) {
  const assignment = "this.abortSignal = options.abortSignal;";
  const resolution = "...this.abortSignal ? { abortSignal: this.abortSignal } : {}";
  const request = "...this.abortSignal ? { signal: this.abortSignal } : {}";
  const backoff = "await sleepWithAbort(delayMs, this.abortSignal);";
  const resolutions = isRelease145(state.patched) ? 1 : 2;
  const counts = [[PROVIDER_EXECUTE, 1], [assignment, 1], [resolution, resolutions], [request, 1], [backoff, 1], ["this.abortSignal", 4 + 2 * resolutions]];
  if (counts.some(([token, count]) => countOccurrences(state.patched, token) !== count)) {
    state.skippedPatches += 1;
    if (state.warn) process.stderr.write(`[letta-code-patch] WARN: lcp-provider-request-cancel anchors drifted in ${state.path}; Stop does not abort the provider request\n`);
    return;
  }
  state.patched = state.patched.replace(PROVIDER_EXECUTE, `  async execute(input2) {
    const providerInput = buildProviderTurnInput(input2);
    const providerAbortController = new AbortController();
    providerInput.abortSignal = providerAbortController.signal;
    const events = await this.adapter.stream(providerInput);
    const stream = createProviderLettaStream(events, estimateProviderContextTokens(providerInput));
    stream.controller.signal.addEventListener("abort", () => providerAbortController.abort(), { once: true });
    return stream;
  }`);
  for (const site of [resolution, request, backoff]) {
    state.patched = state.patched.replaceAll(site, site.replaceAll("this.abortSignal", "(input2.abortSignal ?? this.abortSignal)"));
  }
  state.appliedPatches += 1;
}

// Detached agent_create handlers can overlap. The local store checks and inserts without
// an await, so even a late command cannot create a second member of the same setup.
const firstSetupIdentity = exactOncePatch("lcp-first-setup-identity", [{
  token: `  createAgent(body) {
    const agent2 = this.createAgentRecord(body);`,
  replacement: `  createAgent(body) {
    const setupTag = Array.isArray(body?.tags) && body.tags.find(tag =>
      typeof tag === "string" && /^baken:first-setup:[0-9a-f-]{36}$/.test(tag));
    if (setupTag) {
      for (const saved of this.agents.values()) {
        if (saved.tags?.includes(setupTag)) return this.projectAgent(saved);
      }
    }
    const agent2 = this.createAgentRecord(body);`,
}], "setup retries may create duplicates");

// A rejected key cannot improve with backoff. Stop before either the local model adapter
// or the post-stream run loop can promote an authentication failure to a retry.
const providerLoginFailure = exactOncePatch("lcp-provider-login-failure", [
  {
    token: "function isRetryableLocalProviderError(error65) {",
    replacement: `function __lcpRejectedLogin(detail, status) {
  if (status != null) return status === 401;
  if (detail === "authentication_error") return true;
  if (typeof detail !== "string") return false;
  const match = /^(?:([0-9]{3}) +)?([{].*[}])$/s.exec(detail.trim());
  if (!match || (match[1] && match[1] !== "401")) return false;
  try {
    const root = JSON.parse(match[2]);
    const provider = root.error ?? root;
    const code = root.status ?? root.statusCode ?? provider.status;
    if (code != null && code !== 401) return false;
    return [provider.type, provider.code].some(value =>
      ["authentication_error", "invalid_api_key", "api_key_invalid"].includes(value));
  } catch { return false; }
}
function isRetryableLocalProviderError(error65) {
  if (__lcpRejectedLogin(localProviderErrorDetail(error65), statusCode(error65))) return false;`,
  },
  {
    token: "function shouldRetryPostStreamRunError(opts) {",
    replacement: `function shouldRetryPostStreamRunError(opts) {
  if (__lcpRejectedLogin(opts.detail, opts.status ?? opts.statusCode)) return false;`,
  },
  {
    token: "function normalizeLocalProviderError(error65) {",
    replacement: `function normalizeLocalProviderError(error65) {
  if (__lcpRejectedLogin(localProviderErrorDetail(error65), statusCode(error65))) {
    return { message: "authentication_error", detail: "authentication_error", error_type: "llm_error", retryable: false, stop_reason: "error" };
  }`,
  },
], "invalid provider keys may be retried");

// Preserve the original doubling windows, including the discarded partial first row.
function __lcpListImages(messages, query) {
  const limit = Number(query?.lcp_inline_image_limit ?? -1);
  if (!Number.isSafeInteger(limit) || limit < 0) return messages;
  return messages.map(message => {
    function part(value, index) {
      const source = value?.source ?? value;
      if (value?.type !== 'image' || typeof source.data !== 'string' || source.data.length <= limit) return value;
      const {data, ...metadata} = source;
      const pointer = {message_id: message.id, part_index: index, bytes: Buffer.byteLength(data, 'base64')};
      return {...(value.source ? {...value, source: metadata} : metadata), lcp_image: pointer};
    }
    const row = {...message};
    for (const key of ['content', 'tool_return', 'tool_returns']) {
      if (Array.isArray(row[key])) row[key] = row[key].map(part);
    }
    return row;
  });
}

const listImagePointers = exactOncePatch('lcp-list-image-pointers', [{
  token: 'messages: page.messages,',
  replacement: `messages: (${__lcpListImages.toString()})(page.messages, parsed.query),`,
}], 'Image-heavy history pages may exceed the socket limit.');

const messagePaging = exactOncePatch("lcp-message-paging", [{
  token: "function readJsonlFileSuffix(path33, maxBytes) {",
  replacement: `const __lcpPaging = Symbol("local paging");
function __lcpSuffixReader(path) {
  let offset, stamp, prefix = Buffer.alloc(0), items = [];
  let fallback = false;
  return (maxBytes) => {
    if (fallback || !existsSync31(path)) return readJsonlFileSuffix(path, maxBytes);
    const stat = statSync12(path);
    const fingerprint = [stat.dev, stat.ino, stat.size, stat.mtimeMs, stat.ctimeMs].join(":");
    if (stamp !== undefined && fingerprint !== stamp) {
      fallback = true;
      return readJsonlFileSuffix(path, maxBytes);
    }
    stamp = fingerprint;
    offset ??= stat.size;
    const start = Math.max(0, stat.size - maxBytes);
    const chunk = Buffer.alloc(offset - start);
    if (chunk.length) {
      const fd = openSync5(path, "r");
      try {
        if (readSync4(fd, chunk, 0, chunk.length, start) !== chunk.length) {
          fallback = true;
          return readJsonlFileSuffix(path, maxBytes);
        }
      } finally { closeSync5(fd); }
    }
    offset = start;
    const joined = prefix.length ? Buffer.concat([chunk, prefix]) : chunk;
    const newline = joined.indexOf(10);
    const skip = start === 0 ? 0 : newline < 0 ? joined.length : newline + 1;
    prefix = Buffer.from(joined.subarray(0, skip));
    const added = joined.subarray(skip).toString("utf8").split("\\n")
      .filter(line => line.trim().length > 0).map(line => JSON.parse(line));
    items = added.concat(items);
    return {items, reachedStart: start === 0, stable: true};
  };
}
function readJsonlFileSuffix(path33, maxBytes) {`,
}, {
  token: `    const before = getCursor(body, "before");
    let maxBytes = 64 * 1024;
    for (;; ) {
      const tail = readJsonlFileSuffix(metadata.messagesPath, maxBytes);`,
  replacement: `    const before = getCursor(body, "before");
    let maxBytes = 64 * 1024;
    const suffix = __lcpSuffixReader(metadata.messagesPath);
    const paging = !getIncludedMessageTypes(body) && body[__lcpPaging];
    const earlierProbeHits = paging && new Set();
    for (;; ) {
      const tail = suffix(maxBytes);`,
}, {
  token: `      if (cursorFound && (items.length >= limit4 || tail.reachedStart)) {
        return items;
      }
      if (tail.reachedStart)
        return items;`,
  replacement: `      if ((cursorFound && items.length >= limit4) || tail.reachedStart) {
        if (paging && tail.stable && cursorFound && items.length === limit4) {
          const id = items.at(-1)?.id;
          if (id && (earlierProbeHits.has(id) || projected.some(row => row.id === id))) {
            const probe = this.applyListOptions(projected, {...body, before: id, limit: 1});
            // A probe without a result must still widen unless we reached byte zero.
            if (earlierProbeHits.has(id) || probe.length || tail.reachedStart) {
              paging.hasMore = earlierProbeHits.has(id) || probe.length > 0;
            }
          }
        }
        return items;
      }
      if (earlierProbeHits) {
        const types = getIncludedMessageTypes(body);
        let previous = false;
        const seen = new Set();
        for (const row of projected) {
          if ((!types || types.has(row.message_type)) && !seen.has(row.id)) {
            if (previous) earlierProbeHits.add(row.id);
            seen.add(row.id);
            previous = true;
          }
        }
      }`,
}, {
  token: "  const page = await backend3.listConversationMessages(conversationId, normalizedQuery);",
  replacement: `  const paging = typeof LocalBackend === "function" && backend3 instanceof LocalBackend &&
    order === "desc" && normalizedQuery.after == null && Number.isSafeInteger(normalizedQuery.limit) &&
    normalizedQuery.limit > 0 ? {} : undefined;
  const page = await backend3.listConversationMessages(conversationId,
    paging ? {...normalizedQuery, [__lcpPaging]: paging} : normalizedQuery);`,
}, {
  token: "  const probe3 = await backend3.listConversationMessages(conversationId, {",
  replacement: `  if (paging?.hasMore !== undefined) return {messages, nextBefore, hasMore: paging.hasMore};
  const probe3 = await backend3.listConversationMessages(conversationId, {`,
}], "original suffix reads and paging probe remain active");

// Append calls this synchronously after allocating a turn message. Read the cold
// prefix in chunks, retaining only exceptional legacy IDs, never parsed history.
const unreadTranscriptCheckpoint = exactOncePatch("lcp-unread-transcript-checkpoint", [{
  token: "function validateUnreadTranscriptHead(messagesPath, headBytes, storageDir, conversationDir, activeMessageIds) {\n  if (headBytes <= 0)\n    return;\n  let text;\n  try {\n    const fd = openSync5(messagesPath, \"r\");\n    try {\n      const buffer = Buffer.alloc(headBytes);\n      readSync4(fd, buffer, 0, headBytes, 0);\n      text = buffer.toString(\"utf8\");\n    } finally {\n      closeSync5(fd);\n    }\n  } catch {\n    return;\n  }\n  const lastNewline = text.lastIndexOf(`\n`);\n  if (lastNewline < 0)\n    return;\n  const rows = [];\n  for (const line of text.slice(0, lastNewline + 1).split(`\n`)) {\n    if (line.trim().length > 0)\n      rows.push(JSON.parse(line));\n  }\n  assertNoLegacyUiMessageRows(rows, storageDir, conversationDir);\n  assertNoLegacyUiMessageRows(localTranscriptRowsResult(rows, LOCAL_TRANSCRIPT_MESSAGE_FORMAT, activeMessageIds).messages, storageDir, conversationDir);\n}\n",
  replacement: `const __lcpHeadCheckpoints = new Map();
function validateUnreadTranscriptHead(messagesPath, headBytes, storageDir, conversationDir, activeMessageIds) {
  if (headBytes <= 0) return;
  let fd;
  try { fd = openSync5(messagesPath, "r"); } catch { return; }
  try {
    const stat = __lcpHeadStat(fd);
    const old = __lcpHeadCheckpoints.get(messagesPath);
    __lcpHeadCheckpoints.delete(messagesPath);
    const read = (size, position) => {
      const bytes = Buffer.allocUnsafe(size);
      for (let filled = 0; filled < size;) {
        const n = readSync4(fd, bytes, filled, size - filled, position + filled);
        if (!n) return;
        filled += n;
      }
      return bytes;
    };
    const reusable = old && old.dev === stat.dev && old.ino === stat.ino &&
      stat.size >= old.size && headBytes >= old.offset &&
      (stat.size !== old.size || (stat.mtimeMs === old.mtimeMs && stat.ctimeMs === old.ctimeMs)) &&
      old.window.equals(read(old.window.length, old.offset - old.window.length) ?? Buffer.alloc(0));
    let offset = reusable ? old.offset : 0;
    const legacy = new Set(reusable ? old.legacy : []);
    let fragments = [];
    for (let pos = offset, end = Math.min(headBytes, stat.size); pos < end;) {
      const chunk = read(Math.min(end - pos, 256 * 1024), pos);
      if (!chunk) return;
      let start = 0;
      for (let eol; (eol = chunk.indexOf(10, start)) !== -1; start = eol + 1) {
        const part = chunk.subarray(start, eol);
        const line = (fragments.length ? Buffer.concat([...fragments, part]) : part).toString("utf8");
        fragments = [];
        offset = pos + eol + 1;
        if (!line.trim()) continue;
        const row = JSON.parse(line);
        assertNoLegacyUiMessageRows([row], storageDir, conversationDir);
        if (isLocalTranscriptAppendEntry(row)) {
          if (isLegacyUiMessageRow(row.message)) legacy.add(row.message.id);
          else legacy.delete(row.message.id);
        }
      }
      if (start < chunk.length) fragments.push(chunk.subarray(start));
      pos += chunk.length;
    }
    // Upstream selects the latest row per active ID; changing active IDs must
    // recheck the exceptional IDs even if every prefix byte was already read.
    if (activeMessageIds.length ? activeMessageIds.some(id => legacy.has(id)) : legacy.size) {
      throw new LocalTranscriptRepairRequiredError(storageDir, conversationDir);
    }
    const window = read(Math.min(4096, offset), Math.max(0, offset - 4096));
    const final = __lcpHeadStat(fd);
    if (window && final.size === stat.size && final.mtimeMs === stat.mtimeMs && final.ctimeMs === stat.ctimeMs) {
      if (__lcpHeadCheckpoints.size >= 32) __lcpHeadCheckpoints.delete(__lcpHeadCheckpoints.keys().next().value);
      __lcpHeadCheckpoints.set(messagesPath, { dev: stat.dev, ino: stat.ino, size: stat.size,
        mtimeMs: stat.mtimeMs, ctimeMs: stat.ctimeMs, offset, window, legacy });
    }
  } finally { closeSync5(fd); }
}
import { fstatSync as __lcpHeadStat } from "node:fs";
`,
}], "original synchronous unread-head validation remains active");

// A cold unknown cursor is indistinguishable from a deep one without an index.
// Remember proven misses on an unchanged transcript, without retaining history.
const missingTranscriptCursor = exactOncePatch("lcp-missing-transcript-cursor", [{
  token: 'const __lcpPaging = Symbol("local paging");',
  replacement: `const __lcpPaging = Symbol("local paging");
const __lcpCursorMisses = new WeakMap();
function __lcpCursorStamp(path) {
  try {
    const s = statSync12(path);
    return [path, s.dev, s.ino, s.size, s.mtimeMs, s.ctimeMs].join(":");
  } catch { return undefined; }
}`,
}, {
  token: '    const earlierProbeHits = paging && new Set();',
  replacement: `    const earlierProbeHits = paging && new Set();
    const record = this.conversations.get(key3);
    const stamp = before && record && !this.localMessagesByConversationKey.get(key3)?.length &&
      __lcpCursorStamp(metadata.messagesPath);
    const context = stamp && JSON.stringify(record.in_context_message_ids);
    const miss = stamp && __lcpCursorMisses.get(record);
    const knownMissing = miss && miss.before === before && miss.stamp === stamp && miss.context === context;`,
}, {
  token: '      const items = this.applyListOptions(projected, body);\n      if ((cursorFound && items.length >= limit4) || tail.reachedStart) {',
  replacement: `      const items = this.applyListOptions(projected, body);
      if (stamp && !cursorFound && tail.stable && tail.reachedStart && stamp === __lcpCursorStamp(metadata.messagesPath)) {
        __lcpCursorMisses.set(record, { before, stamp, context });
      }
      if (((cursorFound || (knownMissing && tail.stable && stamp === __lcpCursorStamp(metadata.messagesPath))) && items.length >= limit4) || tail.reachedStart) {`,
}], "original cursor search and fallback remain active");

// Once the latest row for every active ID is in a stable suffix, older rows
// cannot change the selected messages, their source indexes, or the page probe.
const completeActiveMessagePage = exactOncePatch("lcp-complete-active-message-page", [{
  token: '      const { transcript: transcript2, messages: normalizedMessages } = localTranscriptTailMessages(tail.items, metadata.messageFormat, conversation?.in_context_message_ids ?? [], this.storageDir ?? "", metadata.conversationDir);\n      const persistedIds',
  replacement: `      const { transcript: transcript2, messages: normalizedMessages } = localTranscriptTailMessages(tail.items, metadata.messageFormat, conversation?.in_context_message_ids ?? [], this.storageDir ?? "", metadata.conversationDir);
      const activeCount = conversation?.in_context_message_ids?.length ?? 0;
      const completeActivePage = tail.stable && metadata.messageFormat === LOCAL_TRANSCRIPT_MESSAGE_FORMAT &&
        activeCount > 0 && transcript2.messages.length === activeCount;
      const persistedIds`,
}, {
  token: '      if (((cursorFound || (knownMissing && tail.stable && stamp === __lcpCursorStamp(metadata.messagesPath))) && items.length >= limit4) || tail.reachedStart) {',
  replacement: '      if (((cursorFound || (knownMissing && tail.stable && stamp === __lcpCursorStamp(metadata.messagesPath))) && items.length >= limit4) || tail.reachedStart || completeActivePage) {',
}, {
  token: '            if (earlierProbeHits.has(id) || probe.length || tail.reachedStart) {\n              paging.hasMore = earlierProbeHits.has(id) || probe.length > 0;',
  replacement: '            if (earlierProbeHits.has(id) || probe.length || tail.reachedStart || completeActivePage) {\n              paging.hasMore = (!completeActivePage && earlierProbeHits.has(id)) || probe.length > 0;',
}], "original page widening remains active");

// Prompt compilation can await this callback (and memfs-v2 never calls it).
// Keep IDs only, bounded to eight transcripts of up to 64K IDs each.
const transcriptContextCount = exactOncePatch("lcp-transcript-context-count", [{
  token: 'function countLocalTranscriptMessagesOutsideContext(path33, messageFormat, inContextMessageIds) {',
  replacement: `const __lcpContextCounts = new Map();
const __lcpContextFlights = new Map();
import { fstatSync as __lcpCountStat } from "node:fs";
async function countLocalTranscriptMessagesOutsideContext(path, format, context) {
  if (!context.length || !existsSync31(path)) return 0;
  let flight = __lcpContextFlights.get(path);
  if (flight && flight.format !== format) {
    await flight.promise;
    return countLocalTranscriptMessagesOutsideContext(path, format, context);
  }
  if (!flight) {
    flight = { format, promise: __lcpScanContext(path, format).finally(() => __lcpContextFlights.delete(path)) };
    __lcpContextFlights.set(path, flight);
  }
  const { ids, partial } = await flight.promise;
  const active = new Set(context);
  let count = ids.size;
  for (const id of active) if (ids.has(id)) count--;
  if (partial !== undefined && !ids.has(partial) && !active.has(partial)) count++;
  return count;
}
async function __lcpScanContext(path, format) {
  const known = __lcpContextCounts.get(path)?.ids;
  for (let attempt = 0; attempt < 3; attempt++) {
    const snapshot = await __lcpReadContextSnapshot(path, format);
    if (snapshot) return snapshot;
    __lcpContextCounts.delete(path);
  }
  // The count is one line of the prompt: an older number beats a failed turn. The next prompt counts again.
  console.error("[lcp-transcript-context-count] transcript kept changing; using the last known count");
  return { ids: known ?? new Set() };
}
async function __lcpReadContextSnapshot(path, format) {
  let fd;
  try { fd = openSync5(path, "r"); } catch (error) {
    if (error.code === "ENOENT") return { ids: new Set() };
    throw error;
  }
  try {
    const stat = __lcpCountStat(fd);
    const old = __lcpContextCounts.get(path);
    const same = (a, b) => a.dev === b.dev && a.ino === b.ino && a.size === b.size &&
      a.mtimeMs === b.mtimeMs && a.ctimeMs === b.ctimeMs;
    const read = (start, length) => {
      const buffer = Buffer.allocUnsafe(length);
      for (let filled = 0; filled < length;) {
        const n = readSync4(fd, buffer, filled, length - filled, start + filled);
        if (!n) return;
        filled += n;
      }
      return buffer;
    };
    const reusable = old && old.format === format && old.stat.dev === stat.dev && old.stat.ino === stat.ino &&
      (stat.size > old.stat.size || same(stat, old.stat)) &&
      old.window.equals(read(old.offset - old.window.length, old.window.length) ?? Buffer.alloc(0));
    let offset = reusable ? old.offset : 0;
    const ids = reusable && offset === stat.size ? old.ids : new Set(reusable ? old.ids : []);
    const idFrom = (line) => {
      const text = line.toString("utf8");
      if (!text.trim()) return;
      const row = JSON.parse(text);
      const message = format === LOCAL_TRANSCRIPT_LEGACY_MESSAGE_FORMAT ? row : isLocalTranscriptAppendEntry(row) ? row.message : undefined;
      if (isRecord2(message) && typeof message.id === "string") return message.id;
    };
    let fragments = [];
    let window = reusable ? old.window : Buffer.alloc(0);
    for (let pos = offset; pos < stat.size;) {
      const chunk = read(pos, Math.min(stat.size - pos, 256 * 1024));
      if (!chunk) return;
      let start = 0;
      for (let eol; (eol = chunk.indexOf(10, start)) !== -1; start = eol + 1) {
        const part = chunk.subarray(start, eol);
        const id = idFrom(fragments.length ? Buffer.concat([...fragments, part]) : part);
        if (id !== undefined) ids.add(id);
        fragments = [];
        offset = pos + eol + 1;
      }
      if (start < chunk.length) fragments.push(chunk.subarray(start));
      if (start > 0) {
        window = start >= 4096 ? Buffer.from(chunk.subarray(start - 4096, start)) :
          read(Math.max(0, offset - 4096), Math.min(offset, 4096));
        if (!window) return;
      }
      pos += chunk.length;
      await new Promise(resolve => setImmediate(resolve));
    }
    let current;
    try { current = statSync12(path); } catch (error) {
      if (error.code === "ENOENT") return;
      throw error;
    }
    // Count the starting snapshot; leave new bytes for the next count.
    const grew = current.dev === stat.dev && current.ino === stat.ino && current.size > stat.size &&
      window.equals(read(offset - window.length, window.length) ?? Buffer.alloc(0));
    if (!same(stat, current) && !grew) return;
    const partial = fragments.length ? idFrom(Buffer.concat(fragments)) : undefined;
    __lcpContextCounts.delete(path);
    if (ids.size <= 65536) {
      if (__lcpContextCounts.size >= 8) __lcpContextCounts.delete(__lcpContextCounts.keys().next().value);
      __lcpContextCounts.set(path, { offset, window, ids, stat, format });
    }
    return { ids, partial };
  } finally { closeSync5(fd); }
}
function __lcpStockContextCount(path33, messageFormat, inContextMessageIds) {`,
}, {
  token: 'previousMessageCount: typeof options.previousMessageCount === "function" ? options.previousMessageCount() : options.previousMessageCount ?? 0',
  replacement: 'previousMessageCount: typeof options.previousMessageCount === "function" ? await options.previousMessageCount() : options.previousMessageCount ?? 0',
}], "original synchronous prompt-count scan remains active");

// Patch order is significant: each step receives the previous step's output. Each key is the
// step's patch id, the name its applied units are reported under in the boot summary digest.
const PATCH_STEPS = {
  listImagePointers,
  messagePaging,
  unreadTranscriptCheckpoint,
  missingTranscriptCursor,
  completeActiveMessagePage,
  transcriptContextCount,
  agentTaskStatus,
  retryOtid,
  // 0.34.98 has native loadAgentRecord lazy loading; this transform remains old-release-only.
  agentLazyload,
  conversationListMtime,
  settle,
  thinkingSettings,
  thinkingRequest,
  thinkingChokepoint,
  modelSettings,
  localVisionInput,
  visionGate,
  downgradeImages,
  multimodalToolReturn,
  toolReturnContent,
  generateImageTool,
  systemPrompt,
  cloneMap,
  openaiApproval,
  assistantOtid,
  conversationLastRun,
  buildAgentInfo,
  reflectionControls,
  modelCatalog,
  contextCap,
  reflectionHide,
  subagentErrorLog,
  conversationUuid,
  uiMsgUuid,
  memoryLineEndings,
  sessionCwd,
  agentDescription,
  memoryDirToken,
  modelProfile,
  memoryDirExpand,
  skillDir,
  systemPromptTracking,
  conversationTurnLock,
  mailboxChatReceipts,
  liveTokens,
  abortOrphanedRun,
  stopBackgroundBash,
  providerAbort,
  firstSetupIdentity,
  providerLoginFailure,
  turnIdentity,
  conditionalTurnAbort,
  detachedCronTurn,
  turnOutcome,
  turnAuthorityCapability,
  leanSubagent,
  subagentModelSettings,
  subagentNoTools,
  memoryBatchedRead,
  cronPlacement,
  agentMessageTurns,
};

/**
 * Runs every patch step and names each applied unit: a step that lands one patch reports its id,
 * a step that lands several (one per anchor family) reports `id`, `id#2`, `id#3`, ... so the id
 * list always has `appliedPatches` entries.
 *
 * @param {string} raw
 * @param {string} path
 * @param {boolean} warn
 * @returns {{ source: string; appliedPatches: number; skippedPatches: number; appliedIds: string[] }}
 */
function patchLettaCodeSource(raw, path, warn) {
  const state = { patched: raw, appliedPatches: 0, skippedPatches: 0, path, warn };
  /** @type {string[]} */
  const appliedIds = [];
  for (const [id, step] of Object.entries(PATCH_STEPS)) {
    const before = state.appliedPatches;
    step(state);
    for (let unit = 1; unit <= state.appliedPatches - before; unit += 1) {
      appliedIds.push(unit === 1 ? id : `${id}#${unit}`);
    }
  }
  return {
    source: state.patched,
    appliedPatches: state.appliedPatches,
    skippedPatches: state.skippedPatches,
    appliedIds,
  };
}

/**
 * The lowercase hex sha256 of the applied patch ids, sorted by code unit and joined with `\n`:
 * the `lcp:` part of the runtime parity string. Two runtimes that applied the same patches
 * report the same digest whatever order the steps ran in.
 *
 * @param {readonly string[]} ids
 * @returns {string}
 */
export function patchIdsDigest(ids) {
  const ordered = [...ids].sort((left, right) => Number(left > right) - Number(left < right));
  return createHash("sha256").update(ordered.join("\n"), "utf8").digest("hex");
}

/**
 * The boot summary line, without the `[letta-code-patch] ` prefix or a newline.
 *
 * @param {{ appliedPatches: number; skippedPatches: number; appliedIds: readonly string[] }} result
 * @returns {string}
 */
export function bootSummary({ appliedPatches, skippedPatches, appliedIds }) {
  return `lcp-patches applied=${appliedPatches} skipped=${skippedPatches} ids_sha256=${patchIdsDigest(appliedIds)}`;
}

/**
 * Replaces LETTA_PATCH_STATUS_FILE with [summary] through a rename, so a reader never sees a
 * half-written file. A failure is reported and never stops the boot.
 *
 * @param {string} summary
 * @returns {void}
 */
function writeStatusFile(summary) {
  if (!STATUS_FILE) return;
  const temp = `${STATUS_FILE}.${process.pid}.tmp`;
  try {
    writeFileSync(temp, `${summary}\n`, "utf8");
    renameSync(temp, STATUS_FILE);
  } catch (error) {
    rmSync(temp, { force: true });
    process.stderr.write(
      `[letta-code-patch] WARN: cannot write LETTA_PATCH_STATUS_FILE=${STATUS_FILE}: ` +
      `${error instanceof Error ? error.message : String(error)}\n`,
    );
  }
}

/**
 * @param {string} raw
 * @returns {string}
 */
export function patchLettaCodeSourceForTest(raw) {
  return patchLettaCodeSource(raw, "<test>", false).source;
}

/**
 * Full result (applied/skipped counts) for tests that assert the fail-open
 * and unique-match-assertion behavior.
 *
 * @param {string} raw
 * @returns {{ source: string; appliedPatches: number; skippedPatches: number }}
 */
export function patchLettaCodeSourceResultForTest(raw) {
  return patchLettaCodeSource(raw, "<test>", false);
}

/**
 * Applies every patch step to [raw] ahead of time, for a runtime whose node cannot run module hooks
 * (the Android asset build patches letta.js before it ships). Same steps, ids and boot summary as
 * the hook; each step that misses its anchor warns on stderr.
 *
 * @param {string} raw
 * @returns {{ source: string; appliedPatches: number; skippedPatches: number; appliedIds: string[] }}
 */
export function patchLettaCodeBundle(raw) {
  return patchLettaCodeSource(raw, "<bundle>", true);
}

// Exported for tests that eval the helper definition against a stub backend
// to exercise the kind-dispatch semantics of `__lcpConversationLastRunAt`.
// The body is unchanged — only the export is new.
export { CONVERSATION_LAST_RUN_HELPER_DEFINITION };

// Insert injected source after a leading `#!` shebang (which must remain line 1
// for Node to strip it). ESM hoists `import` declarations, so a statement placed
// before them is legal — the only hard constraint is the shebang position.
/**
 * @param {string} source
 * @param {string} helper
 * @returns {string}
 */
function injectHelperAfterShebang(source, helper) {
  if (source.startsWith("#!")) {
    const nl = source.indexOf("\n");
    if (nl >= 0) {
      return source.slice(0, nl + 1) + helper + source.slice(nl + 1);
    }
  }
  return helper + source;
}

function targetPath(url) {
  if (!TARGET_PATH || !url.startsWith("file://")) return null;
  let path;
  try { path = fileURLToPath(url); } catch { return null; }
  return samePath(path, TARGET_PATH) ? path : null;
}

// A `.../@letta-ai/letta-code/letta.js` file URL: the CLI bundle layout on every platform (URLs
// always use forward slashes). The substring prefilter keeps the hot path — one scan per loaded
// module — cheap; only a candidate that looks like a bundle pays for fileURLToPath.
function lettaBundlePath(url) {
  if (!url.includes("@letta-ai/letta-code/letta.js")) return null;
  try { return resolvePath(fileURLToPath(url)); } catch { return null; }
}

/**
 * Loud companion to the pin: a letta-code bundle other than `LETTA_CLI_PATH_REAL` is running
 * unpatched (the lcp-* patches apply to the pin only), which is exactly the silent-unpatched
 * subagent the pin exists to prevent. Logs once per stray bundle; throws (fail-closed) when
 * `LETTA_PATCH_STRICT_PATH=1`.
 *
 * @param {string} url
 * @returns {void}
 */
function reportBundleMismatch(url) {
  if (!TARGET_PATH) return;
  if (!url.startsWith("file://")) return;
  const path = lettaBundlePath(url);
  if (path === null) return;
  if (samePath(path, TARGET_PATH)) return;
  if (reportedBundleMismatches.has(path)) return;
  reportedBundleMismatches.add(path);
  const message =
    `[letta-code-patch] ERROR: bundle mismatch: this process loaded ${path} instead of the ` +
    `pinned LETTA_CLI_PATH_REAL=${TARGET_PATH}; the bundle is running UNPATCHED. Point the ` +
    `symlink/PATH letta at LETTA_CLI_PATH_REAL, or unset LETTA_CLI_PATH_REAL where no pin is intended.\n`;
  if (STRICT_PATH) throw new Error(message);
  process.stderr.write(message);
}

// LETTA_CLI_PATH_REAL may use forward slashes or another drive-letter case on Windows,
// while fileURLToPath returns backslashes, so compare resolved paths (case-insensitive on win32).
function samePath(a, b) {
  const ra = resolvePath(a);
  const rb = resolvePath(b);
  return process.platform === "win32" ? ra.toLowerCase() === rb.toLowerCase() : ra === rb;
}

function sourceText(source) {
  if (typeof source === "string") return source;
  if (source instanceof Uint8Array) return Buffer.from(source).toString("utf8");
  return null;
}

export const PREPARED = "\n// baken-runtime-v1 ";
export const sha256 = data => createHash("sha256").update(data).digest("hex");
export const loaderHash = () => sha256(readFileSync(new URL(import.meta.url)));

/** A mixed loader/bundle installation must not silently claim a different runtime's parity. */
export function preparedSummary(source) {
  const start = source.lastIndexOf(PREPARED);
  if (start < 0) return null;
  const receipt = JSON.parse(source.slice(start + PREPARED.length));
  const digest = sha256(receipt.input + receipt.loader + receipt.summary + source.slice(0, start));
  const complete = /^lcp-patches applied=[1-9]\d* skipped=0 ids_sha256=[0-9a-f]{64}$/.test(receipt.summary);
  if (!complete) throw new Error("Incomplete runtime patch summary");
  if (receipt.loader !== loaderHash() || receipt.output !== digest) {
    throw new Error("Bundled runtime and patch loader do not match");
  }
  return receipt.summary;
}

function reportSummary(summary) {
  process.stderr.write("[letta-code-patch] " + summary + "\n");
  writeStatusFile(summary);
}

/** @type {import("node:module").LoadHook} */
export async function load(url, context, nextLoad) {
  const result = await nextLoad(url, context);
  const path = targetPath(url);
  if (path === null) {
    reportBundleMismatch(url);
    return result;
  }
  const raw = sourceText(result.source);
  if (raw === null) return result;

  const prepared = preparedSummary(raw);
  if (prepared) {
    if (!appliedOnce) reportSummary(prepared);
    appliedOnce = true;
    return result;
  }
  const outcome = patchLettaCodeSource(raw, path, !appliedOnce);
  const { source: patched, appliedPatches } = outcome;

  if (!appliedOnce) {
    // Boot-summary drift alert: after any bundle update the runbook check is
    // that `applied=` matches the expected patch count — a silent fail-open
    // shows up here instead of only as a buried per-patch stderr warn. The
    // ids digest lets a node compare the exact patch set, not just its size.
    reportSummary(bootSummary(outcome));
  }

  if (appliedPatches === 0) return result;

  if (!appliedOnce) {
    process.stderr.write(
      `[letta-code-patch] applied ${appliedPatches} runtime patch(es) to ${path}\n`,
    );
    appliedOnce = true;
  }
  return { ...result, source: patched, shortCircuit: true };
}
