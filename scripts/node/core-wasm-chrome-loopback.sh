#!/usr/bin/env bash
set -euo pipefail
# Runs the browser carrier in headless Chrome against a native node through a local relay.
# Needs Chrome and wasm-bindgen 0.2.127. Not part of CI.
cd "$(dirname "$0")/../../core"
export PATH="$HOME/.cargo/bin:$PATH"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cargo build --locked -p core-wasm --features loopback-proof --profile wasm-release --target wasm32-unknown-unknown
wasm-bindgen --target web --out-dir "$work" target/wasm32-unknown-unknown/wasm-release/letta_iroh_wasm.wasm
tee "$work/index.html" >/dev/null <<'HTML'
<!doctype html><body>WAIT<script type="module">
import init, { IrohAppServerSession, IrohJoinListener } from './letta_iroh_wasm.js';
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
  const listener = await IrohJoinListener.proof_bind(Number(port));
  const join = await listener.accept();
  const inbound = join.take_events().getReader();
  expect((await inbound.read()).value, 'welcome');
  await join.send('ack');
  expect((await inbound.read()).value, 'release');
  join.free();
  // The native peer asserts it observed the close before the listener is shut down.
  const confirmation = await listener.accept();
  const confirmed = confirmation.take_events().getReader();
  expect((await confirmed.read()).value, 'closed');
  confirmation.close();
  confirmation.free();
  await listener.close();
  listener.free();
  const started = performance.now();
  const outcome = await IrohJoinListener.proof_bind(1).then(
    unexpected => { unexpected.free(); return 'unexpected success'; },
    error => error.message,
  );
  expect(outcome, 'sign-in relay did not become reachable');
  if (performance.now() - started > 15000) throw Error('unreachable relay timed out too late');
  console.log('PROOF_OK');
} catch (e) { console.error(`PROOF_FAILED ${e.stack}`); }
</script></body>
HTML
LOOPBACK_HTML="$work/index.html" CARGO_SLOT_LOCAL=1 cargo-slot test --locked -p core-carrier-iroh --test chrome_loopback -- --ignored --nocapture
