import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import assert from 'node:assert/strict';
import { interactiveRoots } from '../mailbox-interactive.mjs';

test('only human activity on eligible chats changes the recipient destination', () => {
  const roots = interactiveRoots();
  const chat = (id, extra = {}) => ({id, agent_id:'a', archived:false, created_at:'t', ...extra});
  const send = (record, otid='cm-android-17') => roots.sent(record, otid);
  const a = chat('a1'), b = chat('a2');
  assert.deepEqual(roots.recent('a'), []);
  send(b); send(a); send(b, 'a2a:notice');
  // Native forks clone history without calling sent().
  chat('unmarked-fork');
  for (const flag of [{hidden:true},{agent_free:true},{archived:true},{parent_agent_id:'p'},{is_subagent:true},{tags:['lane:inbox']},{conversation_class:'autonomous'},{forked_from:'a1'}]) {
    const bad = chat('bad', flag); roots.created(bad, flag); send(bad);
  }
  assert.deepEqual(roots.recent('a').map(r=>r.id), ['a1','a2']);
  assert.deepEqual(roots.recent('other'), []);
  send(b, 'cm-desktop-18');
  assert.equal(roots.recent('a')[0].id, 'a2');
});

test('an app send to a legacy chat survives restart', () => {
  const directory = mkdtempSync(join(tmpdir(), 'mailbox-roots-'));
  try {
    const roots = interactiveRoots(directory);
    assert.deepEqual(roots.recent('agent'), []);
    roots.sent({id:'legacy', agent_id:'agent', archived:false, created_at:'old'}, 'cm-web-abcd');
    assert.deepEqual(interactiveRoots(directory).recent('agent').map(r => r.id), ['legacy']);
  } finally { rmSync(directory, {recursive:true, force:true}); }
});
