import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();
const SKILLS_ANCHOR = '    skills: parseSkills(getStringField(frontmatter, "skills")),';

function extract(source: string, signature: string): string {
  const start = source.indexOf(signature);
  assert.ok(start >= 0, `missing ${signature}`);
  const end = source.indexOf("\n}\n", start);
  return source.slice(start, end + 2);
}

function patchedSource(): string {
  assert.ok(path);
  return patchLettaCodeSourceResultForTest(readFileSync(path, "utf8")).source;
}

/** The real buildSubagentArgs from [source], with its module-level dependencies stubbed. */
function buildArgs(source: string) {
  // lcp-subagent-no-tools moves the --tools decision into a helper buildSubagentArgs calls.
  const helper = source.includes("function subagentToolsArgs(") ? extract(source, "function subagentToolsArgs(") : "";
  const body = `${extract(source, "function buildSubagentArgs(")}\n${helper}`;
  const platform = body.match(/options\.platform \?\? (platform\d+)\(\)/)?.[1];
  assert.ok(platform, "expected a platform helper in buildSubagentArgs");
  const make = new Function(
    platform, "cliPermissions", "sessionPermissions", "NO_BASE_TOOL_SUBAGENT_TYPES", "buildSubagentPrompt",
    `${body}\nreturn buildSubagentArgs;`,
  );
  return make(
    () => "linux",
    { getAllowedTools: () => [], getDisallowedTools: () => [] },
    { getRules: () => ({ allow: [] }) },
    new Set<string>(),
    (_type: string, _config: unknown, prompt: string) => prompt,
  );
}

/** The real resolveSubagentHarnessTools from [source], at a depth where Agent is allowed. */
function harnessTools(source: string) {
  const body = extract(source, "function resolveSubagentHarnessTools(");
  return new Function(
    "getCurrentSubagentDepth", "canLaunchSubagentsAtDepth",
    `${body}\nreturn resolveSubagentHarnessTools;`,
  )(() => 0, () => true);
}

const config = (extra: Record<string, unknown>) => ({ allowedTools: "all", skills: [], ...extra });
const argsFor = (build: Function, type: string, extra: Record<string, unknown>) =>
  build(type, config(extra), undefined, "do the task", undefined, undefined, undefined, { promptTransport: "stdin" });

test("skills none adds --no-skills to a custom subagent and nothing else changes", () => {
  const build = buildArgs(patchedSource());
  const lean = argsFor(build, "lean-worker", { disableSkills: true });
  assert.equal(lean.filter((a: string) => a === "--no-skills").length, 1);
  assert.ok(!lean.includes("--pre-load-skills"));
  const plain = argsFor(build, "lean-worker", {});
  assert.ok(!plain.includes("--no-skills"));
});

test("builtin subagents keep their arguments", () => {
  const original = buildArgs(readFileSync(path!, "utf8"));
  const patched = buildArgs(patchedSource());
  for (const type of ["general-purpose", "reflection", "memory"]) {
    assert.deepEqual(argsFor(patched, type, {}), argsFor(original, type, {}), type);
  }
  assert.equal(argsFor(patched, "reflection", { disableSkills: true }).filter((a: string) => a === "--no-skills").length, 1);
});

test("harnessTools none drops the injected tools; omitted keeps them", () => {
  const resolve = harnessTools(patchedSource());
  assert.deepEqual(resolve("lean-worker", config({ harnessTools: "none" })), []);
  const stock = harnessTools(readFileSync(path!, "utf8"));
  const expected = stock("general-purpose", config({}));
  assert.ok(expected.includes("SendAgentMessage") && expected.includes("Agent"));
  assert.deepEqual(resolve("general-purpose", config({})), expected);
  assert.deepEqual(resolve("lean-worker", config({ allowedTools: ["Read"] })), ["SendAgentMessage"]);
});

test("skills none never becomes a preload named none", () => {
  const source = patchedSource();
  assert.ok(source.includes('getStringField(frontmatter, "skills") === "none" ? [] :'));
});

test("the patch applies once against the pinned bundle and is atomic on drift", () => {
  const raw = readFileSync(path!, "utf8");
  assert.equal(raw.split(SKILLS_ANCHOR).length, 2);
  const result = patchLettaCodeSourceResultForTest(raw);
  assert.equal(result.skippedPatches, 0);
  assert.ok(result.source.includes('config2.harnessTools === "none"'));
  const drifted = patchLettaCodeSourceResultForTest(raw.replace(SKILLS_ANCHOR, SKILLS_ANCHOR.replace("parseSkills", "parseSkillz")));
  assert.equal(drifted.skippedPatches, 1);
  assert.equal(drifted.appliedPatches, result.appliedPatches - 1);
  assert.ok(!drifted.source.includes('config2.harnessTools === "none"'));
  assert.ok(!drifted.source.includes("disableSkills"));
});
