import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();

test("turn identity and conditional stop apply together on the pinned bundle", () => {
  assert.ok(path);
  const { source, appliedIds } = patchLettaCodeSourceResultForTest(readFileSync(path, "utf8"));
  assert.ok(appliedIds.includes("turnIdentity"));
  for (const id of ["conditionalTurnAbort", "detachedCronTurn", "turnOutcome", "turnAuthorityCapability"]) assert.ok(appliedIds.includes(id), id);
  assert.match(source, /turn_authority_v1: true/);
  assert.match(source, /authorityTurnInputs\.set\(turnLease, turnCorrelation\.resolveClientMessageIds\)/);
  assert.match(source, /turn_id: lease\.id/);
  assert.ok(source.includes("const staleTurnCommands = new WeakSet()"));
  assert.ok(source.includes("currentLease?.id !== params.command.turn_id) {\n      staleTurnCommands.add(params.command);\n      return false;"));
  assert.ok(source.includes('staleTurnCommands.delete(parsed) ? { reason: "stale_turn" } : {}'));
});

test("turn patches do not partially apply when an anchor drifts", () => {
  assert.ok(path);
  const raw = readFileSync(path, "utf8");
  const identity = patchLettaCodeSourceResultForTest(raw.replace("function buildLoopStatus(runtime, params) {", "function buildLoopStatus(runtime, params ) {"));
  assert.ok(!identity.appliedIds.includes("turnIdentity"));
  assert.doesNotMatch(identity.source, /authorityTurnInputs/);
  const abort = patchLettaCodeSourceResultForTest(raw.replace("return hasRequestId && hasRunId;", "return hasRunId && hasRequestId;"));
  assert.ok(!abort.appliedIds.includes("conditionalTurnAbort"));
  assert.doesNotMatch(abort.source, /turn_authority_v1: true/);
  const outcome = patchLettaCodeSourceResultForTest(raw.replace('      if (parsed.type === "sync") {', '      if (parsed.type === "sync")  {'));
  assert.ok(!outcome.appliedIds.includes("turnOutcome"));
  assert.doesNotMatch(outcome.source, /turn_authority_v1: true/);
  assert.doesNotMatch(abort.source, /currentLease\?\.id !== params\.command\.turn_id/);
});
