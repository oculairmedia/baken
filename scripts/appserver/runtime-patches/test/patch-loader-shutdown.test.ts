import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { patchLettaCodeSourceForTest } from '../letta-code-patch-loader.mjs';

const bundle = process.env.LETTA_CLI_PATH_REAL;
test('listener SIGTERM releases shells but drains writes and git', {skip: !bundle || process.platform === 'win32'}, () => {
  const source = patchLettaCodeSourceForTest(readFileSync(bundle, 'utf8'));
  const signalHandler = source.match(/function waitForShutdown\(\) \{[\s\S]*?\n\}/)?.[0];
  const drain = source.match(/    const signal = await waitForShutdown\(\);[\s\S]*?Stopped App Server[^;]+;/)?.[0];
  const handler = signalHandler && drain ? `
    const stopMonitorsForProcessExit = () => {}, shutdownMonitors = async () => {};
    ${signalHandler}
    async function drainListener(close) { const handle2 = { close }; ${drain} }
  ` : source.match(/async function waitForShutdown\(close\) \{[\s\S]*?\n\}/)?.[0];
  assert.ok(handler);
  const cwd = mkdtempSync(join(tmpdir(), 'listener-stop-'));
  try {
    const script = `
      const fs = require('node:fs/promises');
      const {execFileSync} = require('node:child_process');
      const git = (...args) => execFileSync('git', args);
      git('init','-q');
      const controller = new AbortController();
      const backgroundTasks = [ {status:'running', abortController:controller} ];
      const shell = setTimeout(() => process.exitCode = 2, 7000);
      const backgroundProcesses = [{status:'running',foregroundBash:false,terminate(){clearTimeout(shell)}}];
      ${handler}
      const stopped = ${signalHandler ? "drainListener" : "waitForShutdown"}(async () => {});
      async function write(path) {
        const file = await fs.open(path,'w');
        await file.write('{"value":');
        if (++opened === files.length) process.kill(process.pid,'SIGTERM');
        await stopped;
        if (!controller.signal.aborted) throw Error('worker still running');
        await new Promise(resolve => setTimeout(resolve, 150));
        await file.write('42}\\n');
        await file.close();
      }
      const files = ['messages.jsonl','agent.json','memory.md'];
      let opened = 0;
      Promise.all(files.map(write)).then(() => {
        git('add','memory.md');
        git('-c','user.name=Test','-c','user.email=test@example.org','commit','-qm','memory');
      });`;
    const result = spawnSync(process.execPath, ['-e',script], {cwd,encoding:'utf8',env:{PATH:process.env.PATH,HOME:cwd}});
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /Stopped App Server/);
    for (const path of ['messages.jsonl','agent.json']) {
      assert.deepEqual(JSON.parse(readFileSync(join(cwd,path),'utf8')), {value:42});
    }
    assert.equal(execFileSync('git',['show','HEAD:memory.md'],{cwd,encoding:'utf8'}),'{"value":42}\n');
  } finally {
    rmSync(cwd,{recursive:true,force:true});
  }
});
