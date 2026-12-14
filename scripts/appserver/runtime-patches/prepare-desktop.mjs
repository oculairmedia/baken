// Called only by the desktop packaging scripts, on the newly staged copy of the pinned CLI.
import { lstatSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import {
  bootSummary, loaderHash, patchLettaCodeBundle, preparedSummary, PREPARED, sha256,
} from "./letta-code-patch-loader.mjs";

/** Prepare the copy that will ship with this loader, never the npm installation. */
function prepareRuntimeSource(raw) {
  if (preparedSummary(raw)) throw new Error("Runtime is already prepared");
  const outcome = patchLettaCodeBundle(raw);
  const summary = bootSummary(outcome);
  if (!outcome.appliedPatches || outcome.skippedPatches) throw new Error("Incomplete runtime: " + summary);
  const input = sha256(raw);
  const loader = loaderHash();
  const output = sha256(input + loader + summary + outcome.source);
  const receipt = { loader, input, output, summary };
  return outcome.source + PREPARED + JSON.stringify(receipt) + "\n";
}

// No path arguments. The launcher enters the isolated staging tree first.
const root = realpathSync(process.cwd());
const file = join(root, "node_modules", "@letta-ai", "letta-code", "letta.js");
const stat = lstatSync(file);
if (!stat.isFile() || realpathSync(file) !== file) throw new Error("Expected a regular staged CLI file");
const source = prepareRuntimeSource(readFileSync(file, "utf8"));
const tmp = file + ".prepare-" + process.pid;
writeFileSync(tmp, source, { flag: "wx", mode: stat.mode });
try {
  renameSync(tmp, file);
} finally {
  rmSync(tmp, { force: true });
}
