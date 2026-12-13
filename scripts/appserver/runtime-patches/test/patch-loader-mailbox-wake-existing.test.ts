import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

test('deployed bundle records root creation and human sends without a native wake hook', () => {
  const path = resolveDeployedLettaBundle();
  assert.ok(path, 'deployed bundle required');
  const result = patchLettaCodeSourceResultForTest(readFileSync(path, 'utf8'));
  assert.equal(result.skippedPatches, 0);
  assert.ok(!result.source.includes('__lettaMailboxWakeExisting'));
  assert.equal(result.source.match(/__mailboxChatReceipt/g)?.length, 2);
  assert.ok(result.source.includes('__mailboxChatReceipt?.("created", conversation, body)'));
  assert.ok(result.source.includes('__mailboxChatReceipt?.("sent", conversation, localMessage.otid)'));
  assert.ok(!result.source.includes('__mailboxChatReceipt?.("created", forked'));
});
