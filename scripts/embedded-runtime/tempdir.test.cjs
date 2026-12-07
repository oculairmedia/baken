const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { test } = require('node:test');

const emulator = path.join(__dirname, 'android-platform-emulation.cjs');
const compat = path.resolve(__dirname, '../../android-compose/letta-code-runtime/runtime/node18-compat.cjs');

test('Android uses an app-owned temp directory and cleans up its private ART stand-in', (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'baken-tempdir-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const shared = path.join(root, 'shared');
  const privateTmp = path.join(root, 'private');
  fs.mkdirSync(shared);
  fs.chmodSync(shared, 0o777);
  fs.mkdirSync(privateTmp, { mode: 0o700 });
  const result = spawnSync(process.execPath, ['--require', emulator, '--require', compat, '-e', `
    const fs = require('node:fs');
    const os = require('node:os');
    const path = require('node:path');
    const executable = process.execPath;
    const scratch = fs.mkdtempSync(path.join(os.tmpdir(), 'scratch-'));
    fs.rmdirSync(scratch);
    console.log(JSON.stringify({
      tmp: os.tmpdir(), executable,
      dirMode: fs.statSync(path.dirname(executable)).mode & 0o777,
      fileMode: fs.statSync(executable).mode & 0o777,
    }));
  `], {
    env: { ...process.env, TMPDIR: shared, TMP: shared, TEMP: shared, LETTA_ANDROID_RUNTIME_TMPDIR: privateTmp },
    encoding: 'utf8',
  });
  assert.equal(result.status, 0, result.stderr);
  const { tmp, executable, dirMode, fileMode } = JSON.parse(result.stdout);
  assert.equal(tmp, fs.realpathSync(privateTmp));
  assert.equal(dirMode, 0o700);
  assert.equal(fileMode, 0o700);
  assert.equal(fs.existsSync(executable), false);
});

test('legacy launch uses the provisioned sibling of the staged preload', (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'baken-legacy-tempdir-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const project = fs.mkdirSync(path.join(root, 'nodejs-project'), { recursive: true });
  const privateTmp = path.join(root, 'tmp');
  fs.mkdirSync(privateTmp, { mode: 0o700 });
  const stagedCompat = path.join(project, 'node18-compat.cjs');
  fs.copyFileSync(compat, stagedCompat);

  const result = spawnSync(process.execPath, [
    '--require', emulator, '--require', stagedCompat, '-e', "process.stdout.write(require('node:os').tmpdir())",
  ], { env: { ...process.env, LETTA_ANDROID_RUNTIME_TMPDIR: '' }, encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stdout, fs.realpathSync(privateTmp));
});

test('Android rejects an explicitly configured world-writable runtime directory', (t) => {
  const shared = fs.mkdtempSync(path.join(os.tmpdir(), 'baken-shared-tempdir-'));
  t.after(() => fs.rmSync(shared, { recursive: true, force: true }));
  fs.chmodSync(shared, 0o777);
  const result = spawnSync(process.execPath, [
    '--require', emulator, '--require', compat, '-e', "require('node:os').tmpdir()",
  ], { env: { ...process.env, LETTA_ANDROID_RUNTIME_TMPDIR: shared }, encoding: 'utf8' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /EACCES/);
});
