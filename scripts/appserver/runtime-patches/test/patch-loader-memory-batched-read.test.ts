import { test } from "node:test";
import assert from "node:assert/strict";
import { stat } from "node:fs/promises";
import { execFileSync as realExecFileSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { bootSummary, patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { dryRunLoader } from "../../letta-code-upgrade.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

// lcp-memory-batched-read: collectCommittedMemoryFiles (the system-prompt compile behind every
// conversation.create) read each committed .md with its own `git show`. The patch reads them with
// one `git cat-file --batch`. These tests evaluate the real function out of the deployed bundle,
// unpatched and patched, against real git repos and compare the results.

const LOADER = fileURLToPath(new URL("../letta-code-patch-loader.mjs", import.meta.url));
const bundlePath = process.env.LETTA_CLI_PATH_REAL || resolveDeployedLettaBundle();

type Call = string[];
type Result = { files: unknown[]; format: string; revision?: string };
type Collect = (memoryDir: string, signal?: AbortSignal) => Result | Promise<Result>;

function slice(source: string, from: string, to: string): string {
  const start = source.indexOf(from);
  const end = source.indexOf(to, start);
  assert.ok(start >= 0 && end > start, `bundle region ${from} .. ${to} not found`);
  return source.slice(start, end);
}

// The function plus every helper it calls, cut out of the bundle verbatim.
function load(source: string, exec: (file: string, args: string[], options: object) => string | Buffer, realBatch = false): Collect {
  if (source.includes("async function collectCommittedMemoryFiles(")) {
    const code = [
      slice(source, "function parseBlockScalar(", "function generateFrontmatter("),
      slice(source, "function isCoreMemoryPath(", "var init_memory_format"),
      slice(source, "function normalizePath3(value) {", "function escapeXmlAttribute2("),
    ].join("\n").replace('await import("node:child_process")', realBatch ? 'await import("node:child_process")' : '({ execFile: batchExec })');
    // Exercise the real git processes through the same fault injection as the legacy loader.
    const bounded = async (file: string, args: string[], options: {cwd: string; signal?: AbortSignal}) => {
      options.signal?.throwIfAborted();
      assert.equal(args[0], "--git-dir=.git");
      try {
        return { stdout: exec(file, args.slice(1), { cwd: options.cwd, encoding: "utf8", stdio: "pipe" }) };
      } catch (error) {
        if (error.code == null && error.status != null) error.code = error.status;
        throw error;
      }
    };
    const batch = (file: string, args: string[], options: object, done: (error: unknown, bytes?: unknown) => void) => {
      assert.equal(args[0], "--git-dir=.git");
      const stdin = {
        on() { return stdin; },
        end(input: string) {
          try { done(null, exec(file, args.slice(1), { ...options, input, encoding: null })); }
          catch (error) { done(error); }
        },
      };
      return { stdin };
    };
    return new Function("execBounded", "batchExec", "stat24", "join82", code + "\nreturn collectCommittedMemoryFiles;")(
      bounded, batch, stat, join,
    ) as Collect;
  }
  const code = [
    slice(source, "function normalizePath(value) {", "function escapeXmlAttribute("),
    slice(source, "function parseBlockScalar(", "function generateFrontmatter("),
    slice(source, "function isCoreMemoryPath(", "var init_memory_format"),
  ].join("\n");
  return new Function("execFileSync3", "existsSync16", `${code}\nreturn collectCommittedMemoryFiles;`)(exec, existsSync) as Collect;
}

function counting(calls: Call[]) {
  return (file: string, args: string[], options: object) => {
    calls.push(args);
    return realExecFileSync(file, args, options as never);
  };
}

function git(dir: string, ...args: string[]) {
  realExecFileSync("git", ["-c", "user.email=t@t", "-c", "user.name=t", ...args], { cwd: dir, stdio: "ignore" });
}

function repo(root: string, name: string, files: Record<string, Buffer | string>): string {
  const dir = join(root, name);
  mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q");
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), content);
  }
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", "fixture");
  return dir;
}

function fixture(): Record<string, Buffer | string> {
  return {
    "system/persona.md": "---\ndescription: Who I am\n---\nI am a persona.\n",
    "system/project/deep/notes.md": "---\ndescription: |\n  block\n  scalar\n---\nnested body\n",
    "reference/with space.md": "---\ndescription: spaced\n---\nspaces in the path\n",
    "reference/ünï côde 日本.md": "---\ndescription: unicode\n---\nunicode in the path\n",
    "empty.md": "",
    "crlf.md": "---\r\ndescription: windows\r\n---\r\nline one\r\nline two\r\n",
    "bom.md": "\uFEFF---\ndescription: bom\n---\nbody\n",
    "binary.md": Buffer.from([0x2d, 0x2d, 0x2d, 0x0a, 0xff, 0xfe, 0x80, 0x00, 0x0a, 0x2d, 0x2d, 0x2d, 0x0a, 0xc3, 0x28, 0x0a]),
    "big.md": `---\ndescription: big\n---\n${"0123456789abcdef".repeat(8 * 1024)}\n`, // 128 KiB
    "notes.txt": "not markdown, never read",
  };
}

const roots: string[] = [];
function scratch(): string {
  const root = mkdtempSync(join(tmpdir(), "lcp-batched-read-"));
  roots.push(root);
  return root;
}
test.after(() => { for (const root of roots) rmSync(root, { recursive: true, force: true }); });

function sources() {
  assert.ok(bundlePath);
  const raw = readFileSync(bundlePath, "utf8");
  const patched = patchLettaCodeSourceResultForTest(raw).source;
  assert.ok(patched.includes("lcp-memory-batched-read"), "the bundle is patched");
  return { raw, patched };
}

test("equivalence: old and patched results are identical on a mixed memfs-v1 repo", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "v1", fixture());
  const oldResult = await load(raw, counting([]))(dir);
  const newResult = await load(patched, counting([]))(dir);
  assert.deepEqual(newResult, oldResult);
  const labels = (newResult.files as { label: string }[]).map((file) => file.label);
  assert.ok(labels.includes("system/project/deep/notes") && labels.includes("reference/with space"));
  assert.ok(labels.includes("empty") && labels.includes("crlf") && labels.includes("big") && labels.includes("binary"));
  assert.equal(labels.some(label => label.includes("ünï")), raw.includes("async function collectCommittedMemoryFiles("),
    "only the NUL-delimited tree preserves unquoted Unicode paths");
  const big = (newResult.files as { label: string; value: string }[]).find((file) => file.label === "big");
  assert.equal(big?.value.length, 16 * 8 * 1024 + 0, "the >64 KiB body is complete");
  assert.equal(newResult.format, "memfs-v1");
});

test("equivalence: memfs-v2 reads only the files the old code read", async () => {
  const { raw, patched } = sources();
  const files = { ...fixture(), "MEMORY.md": "---\ndescription: index\n---\nroot\n", "skills/a/MEMORY.md": "x", "topic/MEMORY.md": "child", "topic/other.md": "not projected" };
  const dir = repo(scratch(), "v2", files);
  const oldCalls: Call[] = [];
  const newCalls: Call[] = [];
  const oldResult = await load(raw, counting(oldCalls))(dir);
  const newResult = await load(patched, counting(newCalls))(dir);
  assert.deepEqual(newResult, oldResult);
  assert.equal(newResult.format, "memfs-v2");
  const read = (calls: Call[]) => calls.filter((args) => args[0] === "show").map((args) => args[1]).sort();
  assert.deepEqual(read(oldCalls).length > 0, true);
  assert.deepEqual(newCalls.filter((args) => args[0] === "show"), [], "nothing needed a fallback read");
  assert.equal(newCalls.filter((args) => args[0] === "cat-file").length, 1);
});

test("process count: the patched path spawns a constant number of git processes", async () => {
  const { raw, patched } = sources();
  for (const count of [5, 300]) {
    const files: Record<string, string> = {};
    for (let i = 0; i < count; i += 1) files[`dir${i % 7}/file-${i}.md`] = `---\ndescription: d${i}\n---\nbody ${i}\n`;
    const dir = repo(scratch(), `n${count}`, files);
    const oldCalls: Call[] = [];
    const newCalls: Call[] = [];
    const oldResult = await load(raw, counting(oldCalls))(dir);
    const newResult = await load(patched, counting(newCalls))(dir);
    assert.deepEqual(newResult, oldResult);
    assert.equal(oldCalls.length, 2 + count, "old: rev-parse, ls-tree, one git show per file");
    assert.deepEqual(newCalls.map((args) => args[0]), ["rev-parse", "ls-tree", "cat-file"], `${count} files`);
  }
});

test("failure: a missing blob falls back to the original per-file behavior", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "missing", fixture());
  // Delete one loose blob: the tree still names it, so `git show` (and the batch) cannot read it.
  const blob = realExecFileSync("git", ["rev-parse", "HEAD:reference/with space.md"], { cwd: dir, encoding: "utf8" }).trim();
  const loose = join(dir, ".git", "objects", blob.slice(0, 2), blob.slice(2));
  assert.ok(existsSync(loose), "a fresh commit stores loose objects");
  unlinkSync(loose);

  const newCalls: Call[] = [];
  if (raw.includes("async function collectCommittedMemoryFiles(")) {
    await assert.rejects(async () => load(raw, counting([]))(dir), /git show/);
    await assert.rejects(async () => load(patched, counting(newCalls))(dir), /git show/);
    assert.ok(newCalls.some(args => args[0] === "show" && args[1].endsWith(":reference/with space.md")));
    return;
  }
  const oldResult = await load(raw, counting([]))(dir);
  const newResult = await load(patched, counting(newCalls))(dir);
  assert.deepEqual(newResult, oldResult);
  assert.ok(!(newResult.files as { label: string }[]).some((file) => file.label === "reference/with space"), "the unreadable file is skipped");
  assert.ok((newResult.files as unknown[]).length >= 5, "the other files are still read");
  assert.ok(newCalls.some((args) => args[0] === "show" && args[1] === "HEAD:reference/with space.md"), "the miss took the old per-file read");
});

test("failure: git cat-file failing outright leaves the old per-file path", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "catfail", fixture());
  const oldResult = await load(raw, counting([]))(dir);
  const calls: Call[] = [];
  const failing = (file: string, args: string[], options: object) => {
    calls.push(args);
    if (args[0] === "cat-file") throw new Error("git cat-file exploded");
    return realExecFileSync(file, args, options as never);
  };
  assert.deepEqual(await load(patched, failing)(dir), oldResult);
  assert.ok(calls.filter((args) => args[0] === "show").length >= 8);
  // A truncated answer must not be trusted either.
  const truncating = (file: string, args: string[], options: object) => {
    const out = realExecFileSync(file, args, options as never);
    return args[0] === "cat-file" ? (out as Buffer).subarray(0, (out as Buffer).length - 3) : out;
  };
  assert.deepEqual(await load(patched, truncating)(dir), oldResult);
});

test("failure: a record whose payload is not followed by the newline terminator is not trusted", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "terminator", { "system/persona.md": "---\ndescription: Who I am\n---\nI am a persona.\n" });
  const oldResult = await load(raw, counting([]))(dir);
  assert.equal((oldResult.files as unknown[]).length, 1);
  const oid = realExecFileSync("git", ["rev-parse", "HEAD:system/persona.md"], { cwd: dir, encoding: "utf8" }).trim();
  // `git cat-file --batch` prints `<oid> blob <size>\n<contents>\n`. Each answer declares one byte
  // but carries two payload bytes (and, in the second, a newline only after the extra byte), so the
  // byte where the terminator belongs is not a newline: the stream is desynchronised, and the
  // length check alone would accept the record as `x` and discard the rest.
  for (const answer of [`${oid} blob 1\nx!`, `${oid} blob 1\nx!\n`]) {
    const calls: Call[] = [];
    const lying = (file: string, args: string[], options: object) => {
      calls.push(args);
      return args[0] === "cat-file" ? Buffer.from(answer, "latin1") : realExecFileSync(file, args, options as never);
    };
    assert.deepEqual(await load(patched, lying)(dir), oldResult, JSON.stringify(answer));
    assert.equal(calls.filter(args => args[0] === "cat-file").length, 1);
    assert.ok(calls.some((args) => args[0] === "show" && args[1].endsWith(":system/persona.md")), "the file took the old per-file read");
  }
});

test("failure: no commits and an unreadable tree behave as before", async () => {
  const { raw, patched } = sources();
  const empty = join(scratch(), "empty");
  mkdirSync(empty);
  git(empty, "init", "-q");
  assert.deepEqual(await load(patched, counting([]))(empty), await load(raw, counting([]))(empty));
  const notRepo = join(scratch(), "plain");
  mkdirSync(notRepo);
  assert.deepEqual(await load(patched, counting([]))(notRepo), await load(raw, counting([]))(notRepo));
});

test("a blob over the 1 MiB limit preserves the original error or skip behavior", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "huge", { "huge.md": `---\ndescription: h\n---\n${"x".repeat(1024 * 1024 + 10)}\n`, "small.md": "small\n" });
  if (raw.includes("async function collectCommittedMemoryFiles(")) {
    await assert.rejects(async () => load(raw, counting([]))(dir), { code: "ENOBUFS" });
    await assert.rejects(async () => load(patched, counting([]))(dir), { code: "ENOBUFS" });
    return;
  }
  const oldResult = await load(raw, counting([]))(dir);
  assert.deepEqual(await load(patched, counting([]))(dir), oldResult);
  assert.deepEqual((oldResult.files as { label: string }[]).map((file) => file.label), ["small"]);
});

test("the deployed collector reads the captured revision even when HEAD changes", async () => {
  const { raw, patched } = sources();
  const dir = repo(scratch(), "snapshot", { "system/persona.md": "before" });
  const original = await load(raw, counting([]))(dir);
  const advance = (file: string, args: string[], options: object) => {
    const result = realExecFileSync(file, args, options as never);
    if (args[0] === "ls-tree") {
      writeFileSync(join(dir, "system/persona.md"), "after");
      git(dir, "commit", "-qam", "advance");
    }
    return result;
  };
  const actualCalls: Call[] = [];
  const result = await load(patched, (file, args, options) => {
    actualCalls.push(args);
    return advance(file, args, options);
  }, true)(dir);
  assert.ok(!actualCalls.some(args => args[0] === "show"), "reads through the real batch process");
  if (raw.includes("async function collectCommittedMemoryFiles(")) {
    assert.deepEqual(result, original);
    const controller = new AbortController();
    const cancelled = new Error("cancelled during listing");
    const cut = (file: string, args: string[], options: object) => {
      const output = realExecFileSync(file, args, options as never);
      if (args[0] === "ls-tree") controller.abort(cancelled);
      return output;
    };
    await assert.rejects(async () => load(patched, cut, true)(dir, controller.signal), cancelled);
  } else {
    assert.equal((result.files[0] as {value: string}).value, "after");
  }
});

test("accounting: the loader reports the patch, a drifted anchor skips only it", async () => {
  assert.ok(bundlePath);
  const raw = readFileSync(bundlePath, "utf8");
  const result = patchLettaCodeSourceResultForTest(raw);
  const expected = raw.includes("  loadAgentRecord(agentId) {") ? 47 : 48;
  assert.equal(result.appliedPatches, expected);
  assert.equal(result.skippedPatches, 0);
  assert.ok(result.appliedIds.includes("memoryBatchedRead"));
  assert.match(bootSummary(result), new RegExp("^lcp-patches applied=" + expected + " skipped=0 ids_sha256=[0-9a-f]{64}$"));

  // The upgrade survey's dry run is read-only: it patches a copy in memory.
  const before = readFileSync(bundlePath);
  const dry = await dryRunLoader(LOADER, bundlePath);
  assert.equal(dry.applied, expected);
  assert.equal(dry.skipped, 0);
  assert.deepEqual(readFileSync(bundlePath), before, "the installed bundle is untouched");

  const drifted = raw.replace('gitOutput(memoryDir, ["show",', 'gitOutput(memoryDir, ["show", ');
  assert.notEqual(drifted, raw);
  const drift = patchLettaCodeSourceResultForTest(drifted);
  assert.equal(drift.appliedPatches, expected - 1);
  assert.deepEqual(drift.appliedIds, result.appliedIds.filter(id => id !== "memoryBatchedRead"));
  assert.equal(drift.skippedPatches, 1);
  assert.ok(!drift.source.includes("__lcpBatchCommittedBlobs"), "the old path runs");
});
