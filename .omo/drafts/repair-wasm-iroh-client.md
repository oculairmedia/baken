---
slug: repair-wasm-iroh-client
status: approved-plan-written
intent: clear
pending-action: write .omo/plans/repair-wasm-iroh-client.md
approach: Replace PR #1205's one-shot/raw protocol with a persistent Rust Iroh session and streamed events, adapt it to shared App Server protocol/client/turn-engine code in Kotlin, replace fake web data/chat with authenticated admin_rpc and real turns, generate bindings reproducibly, fix WASM CI, verify live, and update the existing PR with force-with-lease.
---

# Draft: repair-wasm-iroh-client

## Components (topology ledger)
<!-- Lock the SHAPE before depth. One row per top-level component that can succeed or fail independently. -->
<!-- id | outcome (one line) | status: active|deferred | evidence path -->
1 | Persistent framed Rust/WASM Iroh session | active | PR source + n0 browser examples
2 | Kotlin App Server transport/client adapter | active | sharedLogic transport/client contracts
3 | Real web session, chat, and truthful UI state | active | PR browser repro
4 | Reproducible generated assets and green CI | active | failed CI run 31845857499
5 | Existing PR history, live QA, and delivery | active | PR #1205

## Open assumptions (announced defaults)
<!-- Record any default you adopt instead of asking, so the user can veto it at the gate. -->
<!-- assumption | adopted default | rationale | reversible? -->
Browser route | EndpointId discovery/relay; optional @host suffix never becomes HTTP/WS fallback | official browser examples and live DNS discovery prove this path | yes
Large frames | do not advertise frame_part; reject >1 MiB plain frames | minimal protocol-correct first release | yes
UI | preserve existing Material language; correctness refactor only | user asked to fix transport/client | yes
Delivery | rebase and update PR #1205 with force-with-lease | user selected recommended option | no after push, but reflog/remote SHA recoverable
Testing | strict TDD plus real Playwright QA | protocol/lifecycle regressions require executable evidence | yes

## Findings (cited - path:lines)
- `web/.../WasmAppServerClientGateway.kt:68` uses wrong slashless ALPN and hand-built command JSON.
- `native/iroh-wasm/src/lib.rs:79-117` binds per call and sends raw unframed JSON on one stream.
- `IrohNodeConnection.kt:363-458` requires framed control+stream channels and accepts auth/runtime/input/admin_rpc/sync/abort.
- `LettaWebApp.kt:63-70,80-97,129,616-642` hardcodes a private ticket, seeds fake agents, lies about connectivity, and locally echoes chat.
- Official n0 `browser-echo`/`browser-chat` keep persistent Rust node/channel objects and export ReadableStream events.
- Required shared-multiplatform CI fails two newly activated WASM browser tests.

## Decisions (with rationale)
- Reuse `AppServerProtocol`, `DefaultAppServerClient`, `AppServerRuntimeEventRouter`, and `AppServerTurnEngine`; Rust remains opaque byte transport.
- Explicit URL-scheme transport selection with no cross-scheme fallback.
- Admin reads use existing wrapper `admin_rpc` methods; chat uses runtime_start/input stream frames.
- Generated bindings come from Rust during Gradle/CI builds, not manually checked-in source resources.
- Update existing PR branch after rebasing away the merge commit.

## Scope IN
- Rust codec/session, Kotlin adapter, real web chat state, module cleanup, binding build, tests/CI, matched-wrapper Playwright QA, PR update.

## Scope OUT (Must NOT have)
- Gossip protocol, attachments/file tools, A2UI approvals, PWA, full native parity, unrelated redesign, silent fallback probing, frame_part implementation.

## Open questions
- None. User approved updating PR #1205 in place.

## Approval gate
status: approved
approved-delivery: update PR #1205 with rebase and force-with-lease
<!-- When exploration is exhausted and unknowns are answered, set status: awaiting-approval. -->
<!-- That durable record is the loop guard: on a later turn read it and resume at the gate instead of re-running exploration. -->
