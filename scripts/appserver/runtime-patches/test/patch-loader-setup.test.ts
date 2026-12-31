import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = resolveDeployedLettaBundle();
assert.ok(path);
const {source} = patchLettaCodeSourceResultForTest(readFileSync(path, "utf8"));

test("the local store commits one tagged setup even when two detached creates arrive out of order", () => {
  const start = source.lastIndexOf("  createAgent(body) {", source.indexOf("    const agent2 = this.createAgentRecord(body);"));
  const end = source.indexOf("  createDefaultAgentRecord(agentId) {", start);
  const store = new Function(`return ({ ${source.slice(start,end)} });`)();
  store.agents = new Map();
  store.createAgentRecord = ({name, tags}: {name: string, tags: string[]}) => ({id: String(store.agents.size), name, tags});
  store.projectAgent = (agent: unknown) => agent;
  store.persistAgent = store.ensureConversation = () => {};
  const tags = ["baken:first-setup:5d919f8a-2acd-4a8f-9fff-f93263dfb2b7"];
  const unrelated = store.createAgent({name: "Atlas", tags: []});
  const retry = store.createAgent({name: "Atlas", tags});
  const late = store.createAgent({name: "Old name", tags});
  assert.notEqual(unrelated.id, retry.id);
  assert.equal(late.id, retry.id);
  assert.equal(store.agents.size, 2);
});
