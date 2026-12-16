// Node unit test for web/src/wasmJsMain/resources/iroh-identity.js (letta-mobile-wisqe S1).
// Run: node --test android-compose/web/iroh-identity.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import { webcrypto } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import { forgetIdentity, fromHex, loadOrCreateIdentity, toHex } from './src/wasmJsMain/resources/iroh-identity.js';

// In-memory stand-in for the IndexedDB store; keeps values by reference like structured clone keeps CryptoKeys.
const memoryStore = () => {
    const data = new Map();
    return {
        data,
        get: async (key) => data.get(key),
        put: async (key, value) => { data.set(key, value); },
        delete: async (key) => { data.delete(key); },
    };
};

const subtle = webcrypto.subtle;
const hex = (bytes) => Buffer.from(bytes).toString('hex');

test('creates a 32-byte identity once and returns the same one after a reload', async () => {
    const store = memoryStore();
    const first = await loadOrCreateIdentity({ store, subtle });
    const second = await loadOrCreateIdentity({ store, subtle });
    assert.equal(first.length, 32);
    assert.equal(hex(second), hex(first), 'a reload must dial as the same NodeId');
});

test('stores the secret encrypted under a non-extractable key, never in the clear', async () => {
    const store = memoryStore();
    const secret = await loadOrCreateIdentity({ store, subtle });
    const record = store.data.get('device');
    assert.equal(record.wrapKey.extractable, false, 'wrapping key must be non-extractable');
    await assert.rejects(subtle.exportKey('raw', record.wrapKey));
    assert.notEqual(hex(new Uint8Array(record.ciphertext)).includes(hex(secret)), true);
    assert.equal(JSON.stringify(record).includes(hex(secret)), false);
});

test('a record that does not decrypt to a 32-byte key is replaced, not reused', async () => {
    const store = memoryStore();
    const wrapKey = await subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
    const iv = webcrypto.getRandomValues(new Uint8Array(12));
    const ciphertext = await subtle.encrypt({ name: 'AES-GCM', iv }, wrapKey, new Uint8Array(5));
    store.data.set('device', { wrapKey, iv, ciphertext });
    const secret = await loadOrCreateIdentity({ store, subtle });
    assert.equal(secret.length, 32);
});

test('no WebCrypto (insecure origin) falls back to an ephemeral identity', async () => {
    assert.equal(await loadOrCreateIdentity({ store: memoryStore(), subtle: undefined }), null);
});

test('storage failure falls back to an ephemeral identity instead of throwing', async () => {
    const broken = { get: async () => { throw new Error('private window'); }, put: async () => {}, delete: async () => {} };
    const original = console.warn;
    console.warn = () => {};
    try {
        assert.equal(await loadOrCreateIdentity({ store: broken, subtle }), null);
    } finally {
        console.warn = original;
    }
});

test('forgetIdentity makes the next connect a new NodeId', async () => {
    const store = memoryStore();
    const first = await loadOrCreateIdentity({ store, subtle });
    await forgetIdentity({ store });
    const next = await loadOrCreateIdentity({ store, subtle });
    assert.notEqual(hex(next), hex(first));
});

test('the identity round-trips through hex unchanged (wisqe S1b: how it crosses to Kotlin)', () => {
    const secret = Uint8Array.from({ length: 32 }, (_, i) => (i * 37 + 5) & 0xff);
    const text = toHex(secret);
    assert.equal(text, hex(secret));
    assert.deepEqual(fromHex(text), secret);
    assert.deepEqual(fromHex(text.toUpperCase()), secret);
});

test('fromHex refuses anything that is not whole hex pairs', () => {
    assert.throws(() => fromHex('abc'));
    assert.throws(() => fromHex('zz'));
    assert.deepEqual(fromHex(''), new Uint8Array(0));
});

// Exercise the page's actual bridge in isolation, with a controlled native session and no network.
const page = readFileSync(new URL('./src/wasmJsMain/resources/index.html', import.meta.url), 'utf8');
const bridgeScript = page.match(/<script type="module">([\s\S]+?)<\/script>/)[1]
    .replace(/^\s*import .*;$/gm, '');

function deferred() {
    let resolve;
    const promise = new Promise((done) => { resolve = done; });
    return { promise, resolve };
}

function nativeSession(name, events) {
    const end = deferred();
    const freed = deferred();
    const stream = async function* () { await end.promise; };
    return {
        end, freed,
        take_control_events: stream,
        take_stream_events: stream,
        send_control: async () => { events.push(name + ':send'); },
        cancel_sibling: () => { events.push(name + ':cancel'); },
        close: async () => {
            events.push(name + ':close');
            end.resolve();
        },
        free: () => {
            events.push(name + ':free');
            freed.resolve();
        },
    };
}

async function browserBridge({ identity = true, explicitKey = false } = {}) {
    const window = {};
    const events = [];
    const parent = nativeSession('parent', events);
    const child = nativeSession('child', events);
    parent.open_sibling = async () => child;
    runInNewContext(bridgeScript, {
        window, init: async () => {}, fromHex,
        loadOrCreateIdentity: async () => identity ? new Uint8Array(32) : null,
        IrohAppServerSession: { connect: async () => {
            events.push('bind');
            return parent;
        } },
    });
    const primary = await window.irohConnect('primary', explicitKey ? '01'.repeat(32) : null);
    return { window, events, parent, child, primary };
}

const target = 'ab'.repeat(32);

test('a child uses one existing endpoint and closes independently without another bind', async () => {
    const { window, events, primary } = await browserBridge();
    const id = window.irohBeginSibling(primary, target);
    assert.equal(window.irohBeginSibling(primary, target), null);
    await window.irohAwaitSibling(id);
    assert.equal(window.irohBeginSibling(id, target), null);
    assert.equal(window.irohBeginSibling(primary, target), null);
    await assert.rejects(window.irohOpenCanvasRelay(id), /not connected/);
    await Promise.all([window.irohClose(id), window.irohClose(id)]);
    assert.equal(window.irohSessionState(id), 'closed');
    assert.equal(window.irohSessionState(primary), 'connected');
    await window.irohSendControl(primary, 'frame');
    await window.irohClose(primary);
    assert.deepEqual(events, ['bind', 'child:close', 'child:free', 'parent:send', 'parent:close', 'parent:free']);
});

test('closing a primary cancels a pending loan and disposes a native child that arrives late', async () => {
    const { window, events, parent, child, primary } = await browserBridge();
    const dial = deferred();
    parent.open_sibling = () => dial.promise;
    const id = window.irohBeginSibling(primary, target);
    const rejected = assert.rejects(window.irohAwaitSibling(id), /Could not connect/);
    const closing = window.irohClose(primary);
    assert.equal(window.irohSessionState(id), 'closed');
    assert.equal(window.irohBeginSibling(primary, target), null);
    assert.equal(events.includes('parent:cancel'), true);
    dial.resolve(child);
    await Promise.all([closing, rejected]);
    assert.deepEqual(events, ['bind', 'parent:cancel', 'parent:close', 'child:close', 'child:free', 'parent:free']);
});

test('a cancelled dial retains its slot through cleanup and can then be replaced', async () => {
    const { window, events, parent, child, primary } = await browserBridge();
    const dial = deferred();
    parent.open_sibling = () => dial.promise;
    const id = window.irohBeginSibling(primary, target);
    const closing = window.irohClose(id);
    assert.equal(window.irohBeginSibling(primary, target), null);
    dial.resolve(child);
    await closing;
    parent.open_sibling = async () => nativeSession('next', events);
    const next = window.irohBeginSibling(primary, target);
    await window.irohAwaitSibling(next);
    await window.irohClose(id);
    assert.equal(window.irohSessionState(next), 'connected');
    await window.irohClose(primary);
    assert.equal(window.irohSessionState(next), 'closed');
    assert.deepEqual(events, [
        'bind', 'parent:cancel', 'child:close', 'child:free',
        'next:close', 'parent:close', 'next:free', 'parent:free',
    ]);
});

test('parent loss retires the child immediately but does not free a native send in flight', async () => {
    const { window, events, parent, child, primary } = await browserBridge();
    const id = window.irohBeginSibling(primary, target);
    await window.irohAwaitSibling(id);
    const sending = deferred();
    child.send_control = () => sending.promise;
    const sent = window.irohSendControl(id, 'frame');
    parent.end.resolve();
    await child.end.promise;
    assert.equal(window.irohSessionState(id), 'closed');
    assert.equal(events.includes('child:free'), false);
    assert.throws(() => window.irohSendControl(id, 'later'), /not connected/);
    sending.resolve();
    await Promise.all([sent, child.freed.promise]);
    await window.irohClose(primary);
    assert.equal(events.filter((event) => event === 'child:close').length, 1);
});

test('a rejected native dial releases its reservation without closing the parent', async () => {
    const { window, events, parent, child, primary } = await browserBridge();
    parent.open_sibling = async () => { throw new Error('dial refused'); };
    const failed = window.irohBeginSibling(primary, target);
    await assert.rejects(window.irohAwaitSibling(failed), /Could not connect/);
    await window.irohClose(failed);
    assert.equal(window.irohSessionState(primary), 'connected');
    parent.open_sibling = async () => child;
    const retry = window.irohBeginSibling(primary, target);
    await window.irohAwaitSibling(retry);
    await window.irohClose(primary);
    assert.equal(events.filter((event) => event === 'bind').length, 1);
});

test('an invite or ephemeral primary never lends an identity', async () => {
    for (const options of [{ identity: false }, { explicitKey: true }]) {
        const { window, events, primary } = await browserBridge(options);
        assert.equal(window.irohBeginSibling(primary, target), null);
        await window.irohClose(primary);
        assert.deepEqual(events, ['bind', 'parent:close', 'parent:free']);
    }
});
