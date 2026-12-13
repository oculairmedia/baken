// The Android asset build applies the host loader's lcp steps to letta.js and refuses a bundle that
// any step misses; the shipped summary is the loader's own boot line.
// Run: node --test android-compose/letta-code-runtime/patches/apply-lcp-patches.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { applyLcpPatches } from './apply-lcp-patches.mjs';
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
