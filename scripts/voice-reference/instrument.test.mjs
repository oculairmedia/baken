import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

test("socket diagnostics are bounded and keep approved reference metadata", async () => {
  const window = { WebSocket: EventTarget, Worker: EventTarget, AudioWorkletNode: EventTarget,
                   location: { href: "https://page.example.test/" } };
  class FailedBlob extends Blob {
    arrayBuffer() { return Promise.reject(new Error("generated-private-message")); }
  }
  vm.runInNewContext(readFileSync(new URL("./instrument.js", import.meta.url), "utf8"), {
    window, navigator: { mediaDevices: { getUserMedia() {} } }, performance,
    ArrayBuffer, Blob, URL, URLSearchParams, TextDecoder,
  });
  const socket = new window.WebSocket("wss://socket.example.test/voice?token=generated-private-message&text_seed=42");
  const emit = (data) => socket.dispatchEvent(new MessageEvent("message", { data }));
  const invalidJson = new Uint8Array([7, 123]).buffer;
  emit(invalidJson);
  emit(invalidJson);
  emit(new FailedBlob(["synthetic audio"]));
  emit(new FailedBlob(["synthetic audio"]));
  const payload = JSON.stringify({ text: "x".repeat(1024 * 1024) });
  const encoded = new TextEncoder().encode(payload);
  const valid = new Uint8Array(encoded.length + 1);
  valid[0] = 7;
  valid.set(encoded, 1);
  emit(new Blob([valid]));
  await new Promise((resolve) => setImmediate(resolve));

  assert.equal(window.__ref.wsUrls[0].url, "wss://socket.example.test/voice?text_seed=42");
  const events = window.__ref.events.filter(({ kind }) => kind === "ws_frame_error");
  assert.equal(events.length, 2);
  assert.equal(events.map(({ reason }) => reason).sort().join(","), "invalid_json,read_failed");
  assert.ok(events.every((event) => Object.keys(event).sort().join(",") === "id,kind,reason,t"));
  assert.equal(window.__ref.json.length, 1);
  assert.equal(window.__ref.json[0].d.text.length, 1024 * 1024);
});
