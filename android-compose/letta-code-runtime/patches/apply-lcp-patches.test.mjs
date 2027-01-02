// The Android asset build applies the host loader's lcp steps to letta.js and refuses a bundle that
// any step misses; the shipped summary is the loader's own boot line.
// Run: node --test android-compose/letta-code-runtime/patches/apply-lcp-patches.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { applyLcpPatches, patchDeviceNode18, patchDeviceProvider } from './apply-lcp-patches.mjs';
import {
  bootSummary,
  patchIdsDigest,
  patchLettaCodeBundle,
} from '../../../scripts/appserver/runtime-patches/letta-code-patch-loader.mjs';

test('a bundle the loader steps do not match is refused with the loader summary', () => {
  assert.throws(
    () => applyLcpPatches('console.log("not letta-code");\n', patchLettaCodeBundle, bootSummary),
    /apply-lcp-patches: lcp-patches applied=0 skipped=[1-9]\d* ids_sha256=[0-9a-f]{64}: every lcp step must apply/,
  );
});

test('one skipped step refuses the bundle', () => {
  const partial = () => ({ source: 'patched', appliedPatches: 3, skippedPatches: 1, appliedIds: ['a', 'b', 'c'] });
  assert.throws(() => applyLcpPatches('raw', partial, bootSummary), /applied=3 skipped=1/);
});

test('a bundle every step applies to is patched and carries the boot line', () => {
  const ids = ['modelProfile', 'conversationUuid'];
  const clean = (raw) => ({ source: `${raw}/*patched*/`, appliedPatches: 2, skippedPatches: 0, appliedIds: ids });
  const { source, summary } = applyLcpPatches('raw', clean, bootSummary);
  assert.equal(source, 'raw/*patched*/');
  assert.equal(summary, `lcp-patches applied=2 skipped=0 ids_sha256=${patchIdsDigest(ids)}`);
});

test('only explicit local bridge updates target the device provider', async () => {
  const patched = patchDeviceProvider(`async function connectProvider(input2) {
  const provider2 = resolveProvider(getProviderConfigs(input2.target), input2.providerId);
  return provider2.providerName;
}`);
  const connect = Function('resolveProvider', 'getProviderConfigs', `${patched}; return connectProvider`)(
    (_, id) => ({providerName: id}), () => []);
  const command = {target: 'local', providerId: 'lmstudio', providerName: 'lc-lmstudio'};
  assert.equal(await connect(command), 'lc-lmstudio');
  assert.equal(await connect({...command, target: 'api'}), 'lmstudio');
  assert.equal(await connect({...command, providerName: undefined}), 'lmstudio');
  assert.equal(await connect({...command, providerId: 'another'}), 'another');
  assert.throws(() => patchDeviceProvider(''), /Missing connectProvider/);
});

test('device Node 18 loads files without a static openAsBlob import', async () => {
  const raw = `import { promises as fs14, openAsBlob } from "node:fs";
    export const MINIMUM_NODE_VERSION = "22.0.0";
    export { openAsBlob };`;
  assert.throws(() => patchDeviceNode18(raw + raw), /anchors/);
  const patched = await import(`data:text/javascript,${encodeURIComponent(patchDeviceNode18(raw))}`);
  assert.equal(patched.MINIMUM_NODE_VERSION, '18.20.4');
  const blob = await patched.openAsBlob(new URL(import.meta.url), { type: 'text/javascript' });
  assert.equal(blob.type, 'text/javascript');
  assert.match(await blob.text(), /device Node 18 loads files/);
});
