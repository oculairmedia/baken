import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import http from 'node:http';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const polyfill = fileURLToPath(new URL('../runtime/android-network-polyfill.cjs', import.meta.url));
const run = promisify(execFile);

/** The app's side: like AndroidNetworkBridge, it answers only requests that carry its token. */
async function withBridge(token, use) {
  const seen = [];
  const server = http.createServer((request, response) => {
    const chunks = [];
    request.on('data', (chunk) => chunks.push(chunk));
    request.on('end', () => {
      seen.push(request.url);
      response.setHeader('Content-Type', 'application/json');
      if (request.headers.authorization !== `Bearer ${token}`) {
        response.statusCode = 401;
        response.end(JSON.stringify({ error: { message: 'token is missing or invalid' } }));
      } else if (request.url === '/dns/lookup') {
        response.end(JSON.stringify({ addresses: [{ address: '192.0.2.7', family: 4 }] }));
      } else {
        const asked = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        response.setHeader('x-android-bridge-upstream-status', '200');
        response.end(JSON.stringify({ url: asked.url, key: asked.headers['x-api-key'], bridge: asked.headers.authorization ?? null }));
      }
    });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  try {
    await use(`http://127.0.0.1:${server.address().port}`, seen);
  } finally {
    server.close();
  }
}

function inRuntime(baseUrl, token, code) {
  return run(process.execPath, ['--require', polyfill, '--eval', code], {
    env: {
      PATH: process.env.PATH,
      LETTA_ANDROID_NETWORK_BRIDGE_URL: baseUrl,
      LETTA_ANDROID_NETWORK_BRIDGE_TOKEN: token,
      LETTA_ANDROID_NETWORK_BRIDGE_FORCE_FETCH: '1',
    },
  });
}

test('a model request reaches the provider through the bridge, and the provider never sees the bridge token', () =>
  withBridge('right', async (baseUrl, seen) => {
    const { stdout } = await inRuntime(baseUrl, 'right',
      "fetch('https://provider.example/v1', { method: 'POST', headers: { 'x-api-key': 'k' }, body: '{}' })"
        + '.then((r) => r.text()).then(console.log)');
    assert.deepEqual(JSON.parse(stdout), { url: 'https://provider.example/v1', key: 'k', bridge: null });
    assert.deepEqual(seen, ['/fetch']);
  }));

test('names are resolved through the bridge', () =>
  withBridge('right', async (baseUrl) => {
    const { stdout } = await inRuntime(baseUrl, 'right',
      "require('dns').lookup('provider.example', (error, address) => console.log(error ? error.message : address))");
    assert.equal(stdout.trim(), '192.0.2.7');
  }));

test('a wrong token is refused without showing it', () =>
  withBridge('right', async (baseUrl) => {
    const { stdout } = await inRuntime(baseUrl, 'wrong-token',
      "fetch('https://provider.example').then(() => console.log('open'), (error) => console.log(error.message))");
    assert.equal(stdout.trim(), 'token is missing or invalid');
  }));
