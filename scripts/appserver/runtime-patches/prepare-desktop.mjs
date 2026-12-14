// Called only by the desktop packaging scripts, on the newly staged copy of the pinned CLI.
import { lstatSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { prepareRuntimeSource } from "./letta-code-patch-loader.mjs";

const root = realpathSync(process.argv[2]);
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
