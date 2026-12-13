import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();
const PARSE_ANCHOR = '    allowedTools: parseTools(getStringField(frontmatter, "tools")),';

function patched(): string {
  assert.ok(path);
  return patchLettaCodeSourceResultForTest(readFileSync(path, "utf8")).source;
}

function extract(source: string, signature: string): string {
  const start = source.indexOf(signature);
  assert.ok(start >= 0, `missing ${signature}`);
  return source.slice(start, source.indexOf("\n}\n", start) + 2);
}

/** The patched tool-list helpers, with the bundle's own parseTools and list parser. */
function helpers() {
  const source = patched();
  const body = [
    extract(source, "function parseCommaSeparatedList("),
    extract(source, "function getStringField("),
    extract(source, "function parseTools("),
    extract(source, "function parseSubagentTools("),
    extract(source, "function subagentToolsArgs("),
  ].join("\n");
  return new Function(`${body}\nreturn { parseSubagentTools, subagentToolsArgs };`)();
}

/** The real patched buildSubagentArgs, with module-level dependencies stubbed. */
function buildArgs(source: string) {
  const fns = [extract(source, "function buildSubagentArgs(")];
  if (source.includes("function subagentToolsArgs(")) fns.push(extract(source, "function subagentToolsArgs("));
  const platformIdentifier = source.match(/options\.platform \?\? (platform\d+)\(\)/)?.[1];
  assert.ok(platformIdentifier, "buildSubagentArgs keeps a platform helper");
  return new Function(
    platformIdentifier,
    "cliPermissions", "sessionPermissions", "NO_BASE_TOOL_SUBAGENT_TYPES", "buildSubagentPrompt",
    `${fns.join("\n")}\nreturn buildSubagentArgs;`,
  )(
    () => "linux",
    { getAllowedTools: () => [], getDisallowedTools: () => [] },
    { getRules: () => ({ allow: [] }) },
    new Set<string>(),
    (_t: string, _c: unknown, prompt: string) => prompt,
  );
}

const argsFor = (build: Function, allowedTools: unknown) =>
  build("lean", { allowedTools, skills: [] }, undefined, "go", undefined, undefined, undefined, {
    promptTransport: "stdin",
    extraTools: ["SendAgentMessage"],
  });
const toolsArg = (args: string[]) => {
  const i = args.indexOf("--tools");
  return i < 0 ? undefined : args[i + 1];
};

test("tools: none parses to an empty list; other values keep their meaning", () => {
  const h = helpers();
  assert.deepEqual(h.parseSubagentTools({ tools: "none" }), []);
  assert.deepEqual(h.parseSubagentTools({ tools: " NONE " }), []);
  assert.equal(h.parseSubagentTools({}), "all", "an omitted tools field still means every tool");
  assert.equal(h.parseSubagentTools({ tools: "" }), "all", "a blank tools field still means every tool");
  assert.equal(h.parseSubagentTools({ tools: "all" }), "all");
  assert.deepEqual(h.parseSubagentTools({ tools: "Read, Bash" }), ["Read", "Bash"]);
});

test("an empty tool list launches the child with --tools \"\" and no injected tools", () => {
  const build = buildArgs(patched());
  const args = argsFor(build, []);
  assert.equal(toolsArg(args), "", "zero tools, not the harness extras");
});

test("a non-empty list and \"all\" launch exactly as before", () => {
  const original = buildArgs(readFileSync(path!, "utf8"));
  const lean = buildArgs(patched());
  assert.deepEqual(argsFor(lean, ["Read"]), argsFor(original, ["Read"]));
  assert.deepEqual(argsFor(lean, "all"), argsFor(original, "all"));
  assert.equal(toolsArg(argsFor(lean, ["Read"])), "Read,SendAgentMessage");
  assert.equal(toolsArg(argsFor(lean, "all")), undefined);
});

test("the patch applies once on the pinned bundle and is atomic on drift", () => {
  const raw = readFileSync(path!, "utf8");
  const result = patchLettaCodeSourceResultForTest(raw);
  assert.equal(result.skippedPatches, 0);
  assert.ok(result.source.includes("function parseSubagentTools("));
  const drifted = patchLettaCodeSourceResultForTest(raw.replace(PARSE_ANCHOR, PARSE_ANCHOR.replace("parseTools", "parseToolz")));
  assert.ok(drifted.skippedPatches >= 1);
  assert.ok(!drifted.source.includes("function parseSubagentTools("), "no partial application");
});
