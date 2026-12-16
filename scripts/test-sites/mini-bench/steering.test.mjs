// LETTA_TEST_BUNDLE=/absolute/path/to/letta.js node --test steering.test.mjs (Node 22+)
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {fileURLToPath} from 'node:url';
import {test} from 'node:test';
import assert from 'node:assert/strict';

const probe = fileURLToPath(new URL('./steering.mjs', import.meta.url));
const bundle = process.env.LETTA_TEST_BUNDLE;
for (const mode of ['control', 'steer', 'duplicate', 'redial', 'lost-ack']) {
  test(`App Server tool-three boundary: ${mode}`, {skip: !bundle && 'set LETTA_TEST_BUNDLE'}, async () => {
    const {stdout} = await promisify(execFile)(process.execPath, [probe, bundle, mode]);
    const events = stdout.trim().split('\n').map(line => JSON.parse(line));
    const third = events.findIndex(e => e.event === 'tool' && e.n === 3);
    const next = events.findIndex(e => e.event === 'model.request' && e.n === 4);
    assert.ok(third >= 0 && next > third);
    if (mode === 'lost-ack') {
      assert.deepEqual(events[third+1], {event:'ack.dropped',id:'steer',accepted:true});
      assert.equal(events[third+2].event,'accepted');
    }
    assert.deepEqual(events.slice(third + 1, next).map(e => e.id), {
      control: [], steer: ['steer'], duplicate: ['steer', 'retry'], redial: ['steer'],
      'lost-ack': ['steer', 'retry'],
    }[mode]);
    assert.equal(events.at(-1).event, 'terminal');
  });
}
