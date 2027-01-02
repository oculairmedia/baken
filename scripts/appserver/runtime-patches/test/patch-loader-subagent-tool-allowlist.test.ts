import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

// Bead letta-mobile-jro5n stage S3, second half: "per-agent parent allowlist overriding defaults
// must filter the final composed registry incl. MCP/mod/harness tools (settings agents[].toolset
// only accepts bundled names)". Verified against letta-code 0.34.70: the stock bundle already does
// this, so this file pins the behaviour with NO patch of its own — a bundle upgrade that stops
// filtering any tool source (or starts rejecting non-bundled names) turns it red.
const path = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();
const ALLOWLIST_WIRING =
  "const clientToolAllowlist = options?.clientToolAllowlist ?? toolFilter.getEnabledTools() ?? undefined;";

let rawCache: string | null = null;
let patchedCache: string | null = null;

function raw(): string {
  assert.ok(path);
  return (rawCache ??= readFileSync(path, "utf8"));
}

/** The deployed shape: the pinned bundle with the repo's lcp-* patches applied. */
function patched(): string {
  return (patchedCache ??= patchLettaCodeSourceResultForTest(raw()).source);
}

function extract(source: string, signature: string): string {
  const start = source.indexOf(signature);
  assert.ok(start >= 0, `missing ${signature}`);
  const end = source.indexOf("\n}\n", start);
  return source.slice(start, end + 2);
}

/**
 * The parent side of a subagent launch: the real parseTools (frontmatter `tools:`) and the real
 * buildSubagentArgs, with its module-level dependencies stubbed. [source] may be the raw or the
 * patched bundle; the patched one carries lcp-subagent-no-tools' subagentToolsArgs helper.
 */
function parentArgs(source: string) {
  const fns = [
    extract(source, "function parseCommaSeparatedList("),
    extract(source, "function getStringField("),
    extract(source, "function parseTools("),
    extract(source, "function buildSubagentArgs("),
  ];
  if (source.includes("function subagentToolsArgs(")) fns.push(extract(source, "function subagentToolsArgs("));
  const platform = fns[3]!.match(/options\.platform \?\? (platform\d+)\(\)/)?.[1];
  assert.ok(platform);
  return new Function(
    platform, "cliPermissions", "sessionPermissions", "NO_BASE_TOOL_SUBAGENT_TYPES", "buildSubagentPrompt",
    `${fns.join("\n")}\nreturn { parseTools, buildSubagentArgs };`,
  )(
    () => "linux",
    { getAllowedTools: () => [], getDisallowedTools: () => [] },
    { getRules: () => ({ allow: [] }) },
    new Set<string>(),
    (_t: string, _c: unknown, prompt: string) => prompt,
  );
}

/** The settings-side include resolver (clientPreferences.toolset.include), with a bundled set. */
function aliases(source: string) {
  if (!source.includes("function subagentToolName(")) return "";
  const names = ["AGENT_TOOL_NAMES", "HANDOFF_TOOL_NAMES"].map(name => {
    const assignment = source.match(new RegExp(`${name} = (\\[[^;]+\\]);`));
    assert.ok(assignment);
    return `const ${name} = ${assignment[1]};`;
  });
  return [...names, extract(source, "function subagentToolName(")].join("\n");
}

function settingsInclude(source: string) {
  const mapping = source.match(/TOOL_NAME_MAPPINGS = (\{[^;]*?\});/);
  assert.ok(mapping, "missing TOOL_NAME_MAPPINGS");
  const body = [
    aliases(source),
    `var TOOL_NAME_MAPPINGS = ${mapping[1]};`,
    extract(source, "function getInternalToolName("),
    extract(source, "function resolveIncludedToolNames("),
  ].join("\n");
  return new Function("TOOL_DEFINITIONS", "isRemovedToolName", `${body}\nreturn resolveIncludedToolNames;`)(
    // A representative bundled set: the definition table the real resolver indexes. Only the
    // hasOwn check matters here, so the values are placeholders.
    { Read: 1, Bash: 1, Task: 1, SendAgentMessage: 1 },
    () => false,
  );
}

/**
 * The child's final tool composition: the real capturePreparedToolExecutionContext (the execution
 * snapshot every turn builds its client tools from) with its module-level dependencies stubbed,
 * plus the real ToolFilterManager (the --tools store) and the real name mapping.
 */
function childComposition(source: string) {
  const mapping = source.match(/TOOL_NAME_MAPPINGS = (\{[^;]*?\});/);
  assert.ok(mapping, "missing TOOL_NAME_MAPPINGS");
  const parts = [
    aliases(source),
    `var TOOL_NAME_MAPPINGS = ${mapping[1]};`,
    extract(source, "function getServerToolName("),
    extract(source, "function getInternalToolName("),
    extract(source, "function matchesClientToolAllowlistEntry("),
    ...(source.includes("function selectBuiltInTools(") ? [
      // Bash description rendering is unrelated to whether Bash survives selection.
      'const buildBashDescriptionForPlatform = () => "Bash", resolvedModelForm = form => form;',
      extract(source, "function selectBuiltInTools("),
      extract(source, "function filterNamedClientTools("),
      extract(source, "function excludedClientTools("),
      extract(source, "function parseToolNames("),
    ] : [
    extract(source, "function filterExternalToolsByClientAllowlist("),
    extract(source, "function filterToolRegistryByClientAllowlist("),
    extract(source, "function filterModToolsByClientAllowlist("),
    ]),
    extract(source, "function filterExternalToolsByRuntimeContext("),
    extract(source, "function filterMemoryToolByMemoryFormat("),
    extract(source, "function serializeFunctionOnlyToolPayload("),
    extract(source, "function selectModelFacingExternalTools("),
    extract(source, "function serializeClientTools("),
    ...(extract(source, "function capturePreparedToolExecutionContext(").includes("buildClientToolsFromSnapshot(")
      ? [extract(source, "function buildClientToolsFromSnapshot(")] : []),
    "var MAX_SUBAGENT_DEPTH = 2;",
    extract(source, "function canLaunchSubagentsAtDepth("),
    extract(source, "function applySubagentToolPolicy("),
    'var SUBAGENT_DEPTH_ENV = "LETTA_SUBAGENT_DEPTH";',
    extract(source, "function readSubagentDepth("),
    extract(source, "function getRuntimeExecutionEnv("),
    extract(source, "class ToolFilterManager"),
    extract(source, "function buildExecutionRuntimeContextSnapshot("),
    extract(source, "function capturePreparedToolExecutionContext("),
  ];
  const permissionMode = { getMode: () => "default", setMode: () => {} };
  // capturePreparedToolExecutionContext reads the module-level toolFilter (the --tools store the
  // CLI populates), so hand the factory a real ToolFilterManager instance as that binding.
  const ToolFilterManager = new Function(
    `${source.includes("function parseToolNames(") ? extract(source, "function parseToolNames(") : ""}\n${extract(source, "class ToolFilterManager")}\nreturn ToolFilterManager;`,
  )();
  const toolFilter = new ToolFilterManager();
  const api = new Function(
    "process", "toolFilter", "debugLog", "getCurrentWorkingDirectory", "getRuntimeContext",
    "getCurrentAgentId", "getConversationId", "getSkillsDirectory", "getSkillSources",
    "resolveMemoryToolDirectory", "saveExecutionContext", "getEffectivePermissionModeState", "permissionMode",
    `${parts.join("\n")}\nreturn { capturePreparedToolExecutionContext, toolFilter };`,
  )(
    process,
    toolFilter,
    () => {},
    () => "/tmp",
    () => undefined,
    () => undefined,
    () => "default",
    () => undefined,
    () => undefined,
    () => null,
    (snapshot: { runtimeContext: { conversationId: string } }) => `ctx-${snapshot.runtimeContext.conversationId}`,
    (state: unknown) => state ?? permissionMode,
    permissionMode,
  );
  return { ...api, hasHandoff: source.includes("function subagentToolName(") };
}

// --- fixtures: one tool per source, listed and unlisted ------------------------------------------
const builtIn = (name: string) => ({
  schema: { name, description: `d ${name}`, input_schema: { type: "object" } },
  modelForm: { type: "function", description: `d ${name}`, parameters: { type: "object" } },
  fn: () => {},
});
const external = (name: string) => ({ name, description: `d ${name}`, parameters: { type: "object" } });
const mod = (name: string) => ({ name, description: `d ${name}`, parameters: { type: "object" } });

/** Registry snapshot: built-ins (incl. both harness tools), MCP/external tools, mod tools. */
function snapshot(hasHandoff: boolean) {
  return {
    toolRegistry: new Map([
      ["Read", builtIn("Read")],
      ["Bash", builtIn("Bash")],
      ...(hasHandoff ? ["Agent", "Handoff"] : ["Task"]).map(name => [name, builtIn(name)] as const),
      ["SendAgentMessage", builtIn("SendAgentMessage")], // harness
    ]),
    externalTools: new Map([
      ["mcp__db__query", external("mcp__db__query")],
      ["mcp__github__create_issue", external("mcp__github__create_issue")],
    ]),
    externalExecutor: undefined,
    modTools: new Map([
      ["meridian_canvas", mod("meridian_canvas")],
      ["workflow_helper", mod("workflow_helper")],
    ]),
    modPermissions: new Map(),
  };
}

const ALL_TOOLS = [
  "Agent", "Bash", "Read", "SendAgentMessage",
  "mcp__db__query", "mcp__github__create_issue",
  "meridian_canvas", "workflow_helper",
];

/** Compose a turn's client tools with [toolsFlag] as the --tools the parent passed. */
function compose(child: ReturnType<typeof childComposition>, toolsFlag: string | undefined, clientToolAllowlist?: string[]) {
  child.toolFilter.reset();
  if (toolsFlag !== undefined) child.toolFilter.setEnabledTools(toolsFlag);
  const options: Record<string, unknown> = { workingDirectory: "/tmp" };
  if (clientToolAllowlist !== undefined) options.clientToolAllowlist = clientToolAllowlist;
  const result = child.capturePreparedToolExecutionContext(snapshot(child.hasHandoff), options);
  return result.clientTools.map((tool: { name: string }) => tool.name).sort();
}

const parentArgsFor = (build: { buildSubagentArgs: Function }, allowedTools: unknown, extraTools?: string[]) =>
  build.buildSubagentArgs("lean", { allowedTools, skills: [] }, undefined, "go", undefined, undefined, undefined, {
    promptTransport: "stdin",
    extraTools,
  });
const toolsArg = (args: string[]) => {
  const i = args.indexOf("--tools");
  return i < 0 ? undefined : args[i + 1];
};

test("the settings toolset include path only accepts bundled names", () => {
  // The parenthetical in the bead: settings agents[].toolset (clientPreferences.toolset.include)
  // rejects an MCP or mod name, which is why the parent allowlist is the only way to name one.
  const include = settingsInclude(patched());
  assert.deepEqual(include(["Read"]), ["Read"]);
  assert.throws(() => include(["mcp__db__query"]), /Unknown bundled client tool/);
  assert.throws(() => include(["meridian_canvas"]), /Unknown bundled client tool/);
});

test("the parent accepts and keeps non-bundled names in an explicit named tool list", () => {
  const parent = parentArgs(patched());
  const list = "Read, mcp__db__query, meridian_canvas";
  assert.deepEqual(parent.parseTools(list), ["Read", "mcp__db__query", "meridian_canvas"], "no name is rejected");
  // What the parent hands the child: the named list plus the injected SendAgentMessage.
  const args = parentArgsFor(parent, ["Read", "mcp__db__query", "meridian_canvas"], ["SendAgentMessage"]);
  assert.equal(toolsArg(args), "Read,mcp__db__query,meridian_canvas,SendAgentMessage");
  // Stock and patched bundles launch a named list identically: no patch is needed on this path.
  const stock = parentArgs(raw());
  assert.deepEqual(
    toolsArg(parentArgsFor(stock, ["Read", "mcp__db__query", "meridian_canvas"], ["SendAgentMessage"])),
    "Read,mcp__db__query,meridian_canvas,SendAgentMessage",
  );
});

test("an explicit named list is an exact allowlist over the child's final composed registry", () => {
  const bundles: [label: string, source: string][] = [["raw", raw()], ["patched", patched()]];
  for (const [label, source] of bundles) {
    const child = childComposition(source);
    // The --tools line the parent builds for tools: "Read, mcp__db__query, meridian_canvas".
    const names = compose(child, "Read,SendAgentMessage,mcp__db__query,meridian_canvas");
    assert.deepEqual(names, ["Read", "SendAgentMessage", "mcp__db__query", "meridian_canvas"], label);
    // Per source: only the listed tool of each source reaches the child.
    assert.ok(!names.includes("Bash"), `${label}: unlisted built-in filtered`);
    assert.ok(!names.includes("Agent"), `${label}: unlisted harness tool (Task) filtered`);
    assert.ok(!names.includes("mcp__github__create_issue"), `${label}: unlisted MCP tool filtered`);
    assert.ok(!names.includes("workflow_helper"), `${label}: unlisted mod tool filtered`);
  }
  // And the two sources of truth agree: the deployed (patched) bundle needs no extra patch.
  assert.deepEqual(
    compose(childComposition(raw()), "Read,SendAgentMessage,mcp__db__query,meridian_canvas"),
    compose(childComposition(patched()), "Read,SendAgentMessage,mcp__db__query,meridian_canvas"),
  );
});

test("no list means every tool; tools: none composes zero, harness tools included", () => {
  const child = childComposition(patched());
  const expected = child.hasHandoff ? [...ALL_TOOLS, "Handoff"].sort() : ALL_TOOLS;
  assert.deepEqual(compose(child, undefined), expected, "omitted tools still means every tool");
  assert.deepEqual(compose(child, ""), [], 'the child applies --tools "" to every source');
  // End to end: lcp-subagent-no-tools makes the parent pass --tools "" for tools: none, and the
  // child's composition of that flag is zero tools — built-ins, MCP, mod and harness together.
  const parent = parentArgs(patched());
  const noneArgs = parentArgsFor(parent, [], ["SendAgentMessage"]);
  assert.equal(toolsArg(noneArgs), "");
  assert.deepEqual(compose(child, toolsArg(noneArgs) ?? ""), []);
});

test("harness tools can be named by their model-facing name", () => {
  const child = childComposition(patched());
  // TOOL_NAME_MAPPINGS maps the built-in Task to the model-facing "Agent"; the allowlist matches
  // either form, so a parent list that names "Agent" keeps the subagent-launching tool.
  assert.deepEqual(compose(child, "Read,Agent,SendAgentMessage"), ["Agent", "Read", "SendAgentMessage"]);
  assert.deepEqual(compose(child, "Read,Task"), [child.hasHandoff ? "Handoff" : "Agent", "Read"]);
});

test("the per-input parent allowlist filters the composed registry the same way", () => {
  // The listener path (client_tool_allowlist per input, e.g. the compact agent profile) reaches
  // the same composition through options.clientToolAllowlist instead of the --tools store.
  const child = childComposition(patched());
  assert.deepEqual(
    compose(child, undefined, ["Read", "mcp__db__query", "meridian_canvas"]),
    ["Read", "mcp__db__query", "meridian_canvas"],
  );
  assert.deepEqual(compose(child, undefined, []), [], "an empty per-input allowlist is exact too");
});

test("the allowlist wiring is intact in the deployed bundle", () => {
  // capturePreparedToolExecutionContext must read the allowlist once and hand it to the filter of
  // every source: the built-in registry, the external (MCP) tools and the mod tools. A bundle that
  // unwires any of the three (or stops accepting the --tools store) fails here first.
  const source = patched();
  const result = patchLettaCodeSourceResultForTest(raw());
  assert.equal(result.skippedPatches, 0);
  assert.equal(source.split(ALLOWLIST_WIRING).length, 2, "exactly one allowlist wiring");
  const capture = extract(source, "function capturePreparedToolExecutionContext(");
  for (const filter of source.includes("function selectBuiltInTools(") ? [
    "selectBuiltInTools(snapshot2.toolRegistry,", "filterNamedClientTools(filterExternalToolsByRuntimeContext(",
    "filterNamedClientTools(snapshot2.modTools,",
  ] : [
    "filterToolRegistryByClientAllowlist(",
    "filterExternalToolsByClientAllowlist(",
    "filterModToolsByClientAllowlist(",
  ]) {
    assert.ok(capture.includes(filter), `${filter} must filter the composed registry`);
  }
});
