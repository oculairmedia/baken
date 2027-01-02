// The lcp runtime patches (scripts/appserver/runtime-patches/letta-code-patch-loader.mjs, copied
// beside this script by PrepareEmbeddedLettaCodeAssetsTask) applied to letta.js as published, ahead
// of every other step: the patch steps match source text that the unicode transform's reprint
// changes. A Linux host and the desktop apply the same steps through the loader's module hook at
// load time; the device's in-process libnode 18 is not known to run module hooks (they run on a
// worker thread), so the steps run here and the device starts a letta.js that is already patched.
//
// Every step must apply. A skipped step means the pinned letta-code no longer matches the loader,
// and the device would report a patch set no host has (node.info runtime_patches). The boot summary
// ships beside letta.js as lcp-patches.status for the node to read.
import { readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const STATUS_FILE = 'lcp-patches.status';

/**
 * Patches [raw] with [patchBundle] (the loader's patchLettaCodeBundle) and returns the patched
 * source and the boot summary line [bootSummary] makes of the result. Throws when any step was
 * skipped or none applied.
 *
 * @param {string} raw
 * @param {(raw: string) => { source: string; appliedPatches: number; skippedPatches: number; appliedIds: string[] }} patchBundle
 * @param {(result: { appliedPatches: number; skippedPatches: number; appliedIds: string[] }) => string} bootSummary
 * @returns {{ source: string; summary: string }}
 */
export function applyLcpPatches(raw, patchBundle, bootSummary) {
  const result = patchBundle(raw);
  const summary = bootSummary(result);
  if (result.skippedPatches > 0 || result.appliedPatches === 0) {
    throw new Error(`apply-lcp-patches: ${summary}: every lcp step must apply to the pinned letta-code`);
  }
  return { source: result.source, summary };
}

// connect_provider accepts provider_name but ignores it for API credentials. Keep the
// Android bridge distinct from a user's LM Studio login, including for model lookup.
export function patchDeviceProvider(source) {
  const before = 'const provider2 = resolveProvider(getProviderConfigs(input2.target), input2.providerId);';
  const after = `const configured = resolveProvider(getProviderConfigs(input2.target), input2.providerId);
  const provider2 = input2.target === "local" && input2.providerId === "lmstudio" && input2.providerName === "lc-lmstudio"
    ? { ...configured, providerName: "lc-lmstudio" } : configured;
  if (provider2 !== configured) input2 = { ...input2, providerName: undefined };`;
  const start = source.indexOf('async function connectProvider(input2) {');
  if (start < 0 || !source.slice(start).split('\n')[1].includes(before)) throw new Error('Missing connectProvider anchor');
  return source.slice(0, start) + source.slice(start).replace(before, after);
}

const invoked = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (invoked) {
  const { patchTarget } = await import('./patch-target.mjs');
  const { patchLettaCodeBundle, bootSummary } = await import('./letta-code-patch-loader.mjs');
  const file = patchTarget();
  const { source, summary } = applyLcpPatches(readFileSync(file, 'utf8'), patchLettaCodeBundle, bootSummary);
  writeFileSync(file, patchDeviceNode18(patchDeviceProvider(source)));
  writeFileSync(join(dirname(file), STATUS_FILE), `${summary}\n`);
  console.log(`[embedded-lettacode] ${summary}`);
}

// The old pin has neither constraint. Reject partial upgrades or ambiguous matches.
export function patchDeviceNode18(source) {
  if (!/MINIMUM_NODE_VERSION|openAsBlob/.test(source)) return source;
  const floor = 'MINIMUM_NODE_VERSION = "22.0.0"';
  const imports = [...source.matchAll(/import \{ promises as (\w+), openAsBlob \} from "node:fs";/g)];
  if (source.split(floor).length !== 2 || imports.length !== 1) {
    throw new Error('Unexpected Node 18 compatibility anchors');
  }
  const [[statement, fs]] = imports;
  return source.replace(floor, 'MINIMUM_NODE_VERSION = "18.20.4"')
    .replace(statement, `import { promises as ${fs} } from "node:fs";
async function openAsBlob(path, options) { return new Blob([await ${fs}.readFile(path)], options); }`);
}
