#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
export PATH="$HOME/.cargo/bin:$PATH"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cargo build --locked -p core-wasm --features loopback-proof --profile wasm-release --target wasm32-unknown-unknown
wasm-bindgen --target web --out-dir "$work" target/wasm32-unknown-unknown/wasm-release/letta_iroh_wasm.wasm
tee "$work/index.html" >/dev/null <<'HTML'
<!doctype html><body>WAIT<script type="module">
import init, { IrohAppServerSession } from './letta_iroh_wasm.js';
try {
  await init();
  const [id, port] = location.hash.slice(1).split(':');
  const s = await IrohAppServerSession.connect_loopback(id, Number(port));
  const control = s.take_control_events().getReader();
  const push = s.take_stream_events().getReader();
  const expect = (actual, wanted) => { if (actual !== wanted) throw Error(`${actual} != ${wanted}`); };
  await s.send_control('{"type":"auth"}');
  expect(JSON.parse((await control.read()).value).success, true);
  expect((await push.read()).value, 'initial push');
  expect(await s.proof_call('call'), 'response');
  await s.send_control('x'.repeat(1048577));
  const full = 2097152;
  const waitFull = async () => {
    const deadline = performance.now() + 5000;
    while (s.proof_push_bytes() !== full && performance.now() < deadline) {
      await new Promise(resolve => setTimeout(resolve, 10));
    }
    expect(s.proof_push_bytes(), full);
  };
  await waitFull();
  await s.send_control('ping');
  expect((await control.read()).value, 'pong');
  expect(s.proof_push_bytes(), full);
  expect((await push.read()).value.length, 65536);
  await waitFull();
  await push.cancel();
  expect(s.proof_push_bytes(), 0);
  await s.close();
  s.free();
  console.log('PROOF_OK');
} catch (e) { console.error(`PROOF_FAILED ${e.stack}`); }
</script></body>
HTML
LOOPBACK_HTML="$work/index.html" CARGO_SLOT_LOCAL=1 cargo-slot test --locked -p core-carrier-iroh --test chrome_loopback -- --ignored --nocapture
