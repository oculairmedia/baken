import { test } from "node:test";
import assert from "node:assert/strict";
import * as fs from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

const bundle = resolveDeployedLettaBundle();
test("paging suffix decodes each byte range once and matches the original doubling windows", { skip: !bundle }, (t) => {
  const raw = fs.readFileSync(bundle!, "utf8");
  const patched = patchLettaCodeSourceResultForTest(raw);
  assert.ok(patched.appliedIds.includes("messagePaging"));
  const start = patched.source.indexOf('const __lcpPaging = Symbol(');
  const end = patched.source.indexOf("function jsonl(items)", start);
  const dir = fs.mkdtempSync(join(tmpdir(), "lcp-suffix-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const path = join(dir, "messages.jsonl");
  const source = patched.source.slice(start, end);
  const ranges: [number, number][] = [];
  const read = (fd: number, b: Buffer, off: number, len: number, pos: number) => {
    ranges.push([pos, pos + len]);
    return fs.readSync(fd, b, off, len, pos);
  };
  const { incremental, original } = new Function(
    ...(raw.includes("function readJsonlFileSuffix(path34,")
      ? ["existsSync29", "statSync11", "openSync4", "closeSync4", "readSync3"]
      : ["existsSync31", "statSync12", "openSync5", "closeSync5", "readSync4"]), "path",
    `${source}; return {incremental: __lcpSuffixReader(path), original: readJsonlFileSuffix};`,
  )(fs.existsSync, fs.statSync, fs.openSync, fs.closeSync, read, path);
  const rows = Array.from({ length: 220 }, (_, i) => JSON.stringify({ id: i, text: "é".repeat(i % 7 ? 200 : 4000) }));
  fs.writeFileSync(path, rows.join("\n\n"));
  const limit = fs.statSync(path).size;
  for (let size = 64 * 1024;; size *= 2) {
    const actual = incremental(size);
    const actualRange = ranges.pop()!;
    const expected = original(path, size);
    ranges.pop();
    assert.deepEqual(actual.items, expected.items);
    assert.equal(actual.reachedStart, expected.reachedStart);
    assert.equal(actualRange[1], limit - Math.min(size / 2, size === 65536 ? 0 : limit));
    if (expected.reachedStart) break;
  }
  fs.appendFileSync(path, '\n{"id":999}\n');
  assert.deepEqual(incremental(64 * 1024).items, original(path, 64 * 1024).items);
  fs.writeFileSync(path, '{"id":1000}\n');
  assert.deepEqual(incremental(64 * 1024).items, original(path, 64 * 1024).items);
});

test("paging anchors fail closed as a unit", { skip: !bundle }, () => {
  const raw = fs.readFileSync(bundle!, "utf8");
  const changed = raw.replace("  const probe3 = await backend3.listConversationMessages(conversationId, {", "  const probe3 = await backend3.listConversationMessages(conversationId, /* drift */ {");
  const patched = patchLettaCodeSourceResultForTest(changed);
  assert.ok(!patched.appliedIds.includes("messagePaging"));
  assert.ok(!patched.source.includes("function __lcpSuffixReader("));
});
