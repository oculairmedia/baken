import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { mkdtemp, mkdir, rm, writeFile, readFile, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { moveMemory } from '../memory-move.mjs';

const exec = promisify(execFile);
const contract = JSON.parse(await readFile(new URL('../../../../docs/reference/contracts/memory.move/v1.json', import.meta.url)));
async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'context-placement-'));
  t.after(() => rm(root, {recursive:true, force:true}));
  const runGit = (cwd, args) => exec('git', args, {cwd});
  const git = async (...args) => (await runGit(root, args)).stdout.trim();
  await git('init', '-q');
  await git('config', 'user.name', 'Fixture');
  await git('config', 'user.email', 'fixture@example.invalid');
  await git('config', 'commit.gpgsign', 'false');
  for (const dir of ['system','reference']) await mkdir(join(root, dir));
  await writeFile(join(root, contract.request.from), '---\ndescription: test\n---\nnotes\n');
  await git('add', '.');
  await git('commit', '-qm', 'fixture');
  const request = {...contract.request, expected_head: await git('rev-parse','HEAD')};
  const ctx = {root, agentId:request.agent_id, runGit, withMemoryOperation: (dir, action) => {
    assert.equal(dir, root);
    return action();
  }};
  return {root, request, ctx, git};
}

test('promote and defer in one revision each, preserving bytes and rejecting stale requests', async t => {
  const {request, ctx, git} = await fixture(t);
  const blob = await git('rev-parse', `HEAD:${request.from}`);
  const result = await moveMemory(request, ctx);
  assert.equal(result.success, true);
  assert.equal(await git('rev-parse','HEAD^'), request.expected_head);
  assert.equal(await git('rev-parse', `HEAD:${request.to}`), blob);
  assert.equal((await moveMemory(request, ctx)).error, 'stale');
  const back = await moveMemory({...request, from:request.to, to:request.from, expected_head:result.sha}, ctx);
  assert.equal(back.success, true);
  assert.equal(await git('rev-parse','HEAD^{tree}'), await git('rev-parse','HEAD~2^{tree}'));
});

test('refuse other agents, traversal, symlinks and collisions', async t => {
  const {root, request, ctx, git} = await fixture(t);
  assert.equal((await moveMemory({...request, agent_id:'other'},ctx)).error, 'forbidden');
  assert.equal((await moveMemory({...request, from:'../notes.md'},ctx)).error, 'invalid_path');
  await symlink('reference', join(root,'alias'));
  assert.equal((await moveMemory({...request, from:'alias/notes.md'},ctx)).error, 'invalid_path');
  await writeFile(join(root,request.to),'keep');
  assert.equal((await moveMemory(request,ctx)).error,'occupied');
  assert.equal(await readFile(join(root,request.to),'utf8'),'keep');
  assert.equal(await git('rev-parse','HEAD'),request.expected_head);
});

test('a refused commit restores the original checkout and index', async t => {
  const {root, request, ctx, git} = await fixture(t);
  const runGit = (cwd,args) => args.includes('commit') ? Promise.reject(new Error('refused')) : ctx.runGit(cwd,args);
  assert.equal((await moveMemory(request,{...ctx,runGit})).error,'commit_failed');
  assert.equal(await git('status','--porcelain'),'');
  await writeFile(join(root,request.from),'unsaved');
  assert.equal((await moveMemory(request,ctx)).error,'dirty');
});
