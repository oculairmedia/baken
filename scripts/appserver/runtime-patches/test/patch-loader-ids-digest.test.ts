import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { chmodSync, closeSync, existsSync, mkdirSync, mkdtempSync, openSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { spawnSync } from "node:child_process";
import { bootSummary, patchIdsDigest, patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";

// The boot summary carries the sha256 of the sorted applied patch ids, and the loader can write
// the same line to LETTA_PATCH_STATUS_FILE, so a node that does not supervise the App Server can
// still compare the exact patch set with another node's.

const REGISTER = fileURLToPath(new URL("../letta-code-patch-register.mjs", import.meta.url));
const SUMMARY = /^lcp-patches applied=(\d+) skipped=(\d+) ids_sha256=([0-9a-f]{64})$/;

// The orphaned-run abort anchor alone: exactly one step finds its anchor, every other step skips.
const ABORT_ANCHOR = `  if (params.command.run_id && (!hasCurrentTurn || params.command.run_id !== lifecycleSnapshot.runId)) {
    return false;
  }
  if (!hasCurrentTurn && !hasPendingApprovals) {
    return false;
  }`;

function sha256(text: string): string {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

test("ids digest: sha256 of the sorted ids joined by newlines, whatever order they arrive in", () => {
  const expected = sha256("alpha\nbeta\ngamma");
  assert.equal(patchIdsDigest(["gamma", "alpha", "beta"]), expected);
  assert.equal(patchIdsDigest(["beta", "gamma", "alpha"]), expected);
  assert.notEqual(patchIdsDigest(["alpha", "beta"]), expected);
  assert.equal(patchIdsDigest([]), sha256(""));
  assert.equal(patchIdsDigest(["z", "a", "Z", "a"]), sha256("Z\na\na\nz"));
});

test("ids digest: one id per applied patch, named by its step", () => {
  const result = patchLettaCodeSourceResultForTest(ABORT_ANCHOR);
  assert.equal(result.appliedPatches, 1);
  assert.deepEqual(result.appliedIds, ["abortOrphanedRun"]);

  const nothing = patchLettaCodeSourceResultForTest("// unrelated\n");
  assert.equal(nothing.appliedPatches, 0);
  assert.deepEqual(nothing.appliedIds, []);
  assert.ok(nothing.skippedPatches > 0);
});

test("ids digest: the boot summary keeps the counts first and appends the digest", () => {
  const result = patchLettaCodeSourceResultForTest(ABORT_ANCHOR);
  const line = bootSummary(result);
  const match = SUMMARY.exec(line);
  assert.ok(match, line);
  assert.equal(Number(match[1]), result.appliedPatches);
  assert.equal(Number(match[2]), result.skippedPatches);
  assert.equal(match[3], sha256("abortOrphanedRun"));
  // The runbook and cutover checks still match the count prefix.
  assert.ok(line.includes(`applied=${result.appliedPatches} skipped=${result.skippedPatches}`));
});

// Run the way production does: NODE_OPTIONS=--import=<register> with the bundle as the main entry.
const ENTRY_SOURCE = "console.log('entry ok');\nawait new Promise((resolve) => setTimeout(resolve, 300));\n";

function pinnedBundle(root: string): string {
  const dir = join(root, "letta-code-1.0.0", "node_modules", "@letta-ai", "letta-code");
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(dir, "package.json"), JSON.stringify({ name: "@letta-ai/letta-code", version: "1.0.0", type: "module" }));
  const path = join(dir, "letta.js");
  writeFileSync(path, ENTRY_SOURCE);
  chmodSync(path, 0o755);
  return path;
}

function runWithRegister(root: string, entry: string, env: Record<string, string>) {
  const errPath = join(root, "stderr.log");
  const errFd = openSync(errPath, "w");
  try {
    const child = spawnSync(process.execPath, [entry], {
      encoding: "utf8",
      env: { PATH: process.env.PATH ?? "", NODE_OPTIONS: `--import=${pathToFileURL(REGISTER).href}`, ...env },
      stdio: ["ignore", "pipe", errFd],
      timeout: 60_000,
    });
    return { ...child, stderr: readFileSync(errPath, "utf8") };
  } finally {
    closeSync(errFd);
  }
}

test("status file: the loader writes its boot summary to LETTA_PATCH_STATUS_FILE", (t) => {
  const root = mkdtempSync(join(tmpdir(), "lcp-status-file-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const pinned = pinnedBundle(root);
  const statusFile = join(root, "lcp-patches.status");

  const child = runWithRegister(root, pinned, { LETTA_CLI_PATH_REAL: pinned, LETTA_PATCH_STATUS_FILE: statusFile });

  assert.equal(child.status, 0, child.stderr);
  const bootLine = child.stderr.split("\n").find((line) => line.includes("lcp-patches applied="));
  assert.ok(bootLine, child.stderr);
  const written = readFileSync(statusFile, "utf8");
  assert.equal(written, `${bootLine.replace("[letta-code-patch] ", "")}\n`);
  assert.match(written.trim(), SUMMARY);
  assert.ok(!existsSync(`${statusFile}.${child.pid}.tmp`), "the temp file is renamed into place");
});

test("status file: an unwritable path warns and the bundle still runs", (t) => {
  const root = mkdtempSync(join(tmpdir(), "lcp-status-file-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const pinned = pinnedBundle(root);
  const statusFile = join(root, "missing-dir", "lcp-patches.status");

  const child = runWithRegister(root, pinned, { LETTA_CLI_PATH_REAL: pinned, LETTA_PATCH_STATUS_FILE: statusFile });

  assert.equal(child.status, 0, child.stderr);
  assert.match(child.stdout, /entry ok/);
  assert.match(child.stderr, /WARN: cannot write LETTA_PATCH_STATUS_FILE/);
  assert.match(child.stderr, /lcp-patches applied=\d+ skipped=\d+ ids_sha256=[0-9a-f]{64}/);
  assert.ok(!existsSync(dirname(statusFile)));
});
