# repair-wasm-iroh-client - Work Plan

## TL;DR (For humans)

**What you'll get:** PR #1205 will become a real browser client: it will connect through Iroh, load actual agents and conversations, send real turns, stream assistant replies, show honest connection errors, and build reproducibly in CI.

**Why this approach:** The official Iroh examples prove the browser lifecycle pattern: one persistent node with streamed events. We will combine that pattern with Letta's existing protocol/client/turn engine instead of maintaining a second hand-written protocol.

**What it will NOT do:** This repair will not add gossip chat, attachment/file-tool execution, PWA support, or complete Android/Desktop feature parity. It will not silently probe HTTP/WebSocket endpoints when an Iroh connection fails.

**Effort:** Large
**Risk:** High - the change crosses Rust/WASM, Kotlin Multiplatform, a live QUIC protocol, browser lifecycle, generated assets, and required CI.
**Decisions to sanity-check:** Browser Iroh uses EndpointId discovery/relay; plain frames are supported first without advertising `frame_part`; PR #1205 is updated in place with a safe force-with-lease.

Your next move: start work now, or request the optional dual high-accuracy plan review. Full execution detail follows below.

---

> TL;DR (machine): Large/high-risk repair of PR #1205: persistent Iroh WASM transport, shared App Server client/turn engine, real web chat, deterministic generated assets, browser QA, and green required CI.

## Scope
### Must have
- Update existing PR #1205 and remote branch `feat/wasm-iroh-web-client`; remove its merge-from-main commit by rebasing onto current `origin/main`.
- Replace one-shot `dial_and_send` with one persistent Rust browser endpoint/session following the lifecycle/event-stream patterns in n0's `browser-echo` and `browser-chat` examples.
- Use exact ALPN `/letta/appserver/0`, opening the control bidi stream first and the stream bidi stream second; finish only the stream channel's send half.
- Encode/decode Letta's 4-byte unsigned big-endian length-prefixed UTF-8 JSON frames, including fragmented reads, multiple frames, bounded lengths, and typed protocol errors.
- Keep App Server JSON semantics in Kotlin: use `AppServerProtocol`, `DefaultAppServerClient`, `AppServerRequestRegistry`, `AppServerRuntimeEventRouter`, and `AppServerTurnEngine` rather than hand-built Rust/JS JSON.
- Authenticate before admin reads or turns. Do not advertise `frame_part` in this PR; reject plain frames over `DEFAULT_MAX_FRAME_BYTES` before sending.
- Use `admin_rpc` methods already served by `IrohNodeConnection` for agent roster, conversation list/create, and message hydration; use runtime_start/input stream frames for real chat turns.
- Route schemes explicitly: `iroh://` uses Iroh only; `http(s)://` and `ws(s)://` use Ktor App Server WebSocket only. Never derive HTTP/WS URLs from an Iroh ticket.
- Start unconfigured with no backend URL, no fake agents, no fake assistant response, and no network traffic. Connection UI must distinguish unconfigured, connecting, authenticated, protocol error, disconnected, and user-closed states from observed transport/auth events.
- Close old streams, pending requests, Rust session, and endpoint on config replacement, navigation disposal, or explicit disconnect; reject stale-generation events.
- Generate JS/WASM bindings from Rust source into `build/generated` using pinned compatible tooling; generated binaries are not the source of truth.
- Fix all newly activated WASM tests without skipping them and add Rust, Kotlin/WASM, controller, UI-state, and browser regression coverage.
- Add CI coverage for Rust WASM and `:web:wasmJsBrowserDistribution`; preserve all existing Android, desktop, shared-multiplatform, and performance gates.
- Verify against a temporary matched local wrapper and real App Server with Playwright at phone, tablet, and desktop widths, capturing console/network/trace/screenshot evidence.
### Must NOT have (guardrails, anti-slop, scope boundaries)
- No iroh-gossip dependency or copying of browser-chat's application protocol; those examples are references only for persistent browser nodes, event streams, EndpointId dialing, and binding generation.
- No direct `agent_list` construction, `{"channel":"control"...}` payloads, raw JSON writes, or protocol semantics in Rust/JavaScript.
- No silent Iroh-to-WebSocket/REST fallback, localhost/LAN probing, hardcoded ticket, private IP, node ID, access token, or cloud URL pointing to `app.letta.com` instead of `api.letta.com`.
- No full `frame_part` implementation or capability advertisement in this PR; no pretending oversized frames succeeded.
- No local assistant echo, seeded demo agents, green status based on a nonblank URL, swallowed `CancellationException`, or unbounded background jobs.
- No full Android/Desktop parity, attachments, workspace-to-agent file access, A2UI/tool approval UI, PWA/service worker, or unrelated visual redesign.
- No keeping the current unused desktop dependency on `:shared-ui`; either delete the unnecessary module/extraction or retain only files proven necessary by the final web build.
- No manual edits to generated JS, `.d.ts`, or `.wasm`; no committed debug logs, screenshots, tokens, tickets, `.debug-journal.md`, or `.omo/evidence`.
- No direct push to `main`, no merge of `main` into the feature branch, no `--force`; only `--force-with-lease` to the existing PR branch after all local gates pass.

## Verification strategy
> Zero human intervention - all verification is agent-executed.
- Test decision: strict TDD. Rust uses built-in tests plus wasm-target check/clippy; Kotlin uses `kotlin.test`, coroutine tests, and WASM browser tests; UI/session state uses pure reducer/controller tests; end-to-end QA uses the Playwright MCP against a production browser distribution and temporary local wrapper.
- Every behavioral todo starts with a failing test, records the expected red failure, applies the minimum implementation, and records the green result.
- Evidence: use the task-specific `.omo/evidence/task-N-repair-wasm-iroh-client.*` filenames listed in each todo; browser evidence includes trace/network/console and screenshots at 375x667, 768x1024, and 1280x800.
- Security evidence: dependency/license audit, secret scan, and browser console assertions showing no token, full ticket, message body, or full frame JSON.
- Performance evidence: production bundle inventory and real-browser audit. Existing Compose/Skiko WASM baseline size is reported explicitly; functional repair must not add an unexplained second copy of Iroh or Compose assets.

## Execution strategy
### Parallel execution waves
> Target 5-8 todos per wave. Fewer than 3 (except the final) means you under-split.
- Wave 0: Todo 1 only; establish isolated branch, bead, baseline evidence, and debug journal before edits.
- Wave 1: Todos 2-4 in parallel; repair KMP/WASM baseline tests, build the pure Rust frame contract, and remove unrelated/shared-UI scope debt while preserving compilation.
- Wave 2: Todos 5-7; implement the persistent Rust session, deterministic binding build, then the Kotlin transport adapter.
- Wave 3: Todos 8-9; wire authenticated admin/turn behavior and replace fake UI state with real session-driven state.
- Wave 4: Todo 10; add CI/security/reproducibility gates after all surfaces stabilize.
- Wave 5: Todo 11; run live browser QA, complete full gates/reviews, commit/push, and update PR #1205.

### Dependency matrix
| Todo | Depends on | Blocks | Can parallelize with |
| --- | --- | --- | --- |
| 1 | - | 2-11 | - |
| 2 | 1 | 10, 11 | 3, 4 |
| 3 | 1 | 5, 7 | 2, 4 |
| 4 | 1 | 9, 10 | 2, 3 |
| 5 | 3 | 6, 7, 8 | 2, 4 |
| 6 | 5 | 7, 10 | 2, 4 |
| 7 | 3, 5, 6 | 8, 9, 10 | - |
| 8 | 5, 7 | 9, 10, 11 | - |
| 9 | 4, 8 | 10, 11 | - |
| 10 | 2, 4, 6, 7, 8, 9 | 11 | - |
| 11 | 2-10 | - | Final reviewers F1-F4 |

## Todos
> Implementation + Test = ONE todo. Never separate.
<!-- APPEND TASK BATCHES BELOW THIS LINE WITH edit/apply_patch - never rewrite the headers above. -->
- [ ] 1. Establish the isolated PR repair branch, bead, and reproducible red baseline
  What to do / Must NOT do: Create and claim one P1 bug bead for PR #1205. Fetch `origin`, create worktree `.letta/worktrees/fix-pr-1205-wasm-iroh` on local branch `fix/pr-1205-wasm-iroh` from `origin/feat/wasm-iroh-web-client`, rebase it onto `origin/main`, and verify `git log origin/main..HEAD --merges` is empty. Create an untracked `.debug-journal.md` in that worktree and add it to that worktree's `.git/info/exclude`. Capture the current CI failures, production WASM build, Rust check, browser ALPN failure, false connected state, fake chat behavior, and unexpected private-network requests before editing. Do not touch the dirty root checkout or push yet.
  Parallelization: Wave 0 | Blocked by: - | Blocks: 2-11
  References (executor has NO interview context - be exhaustive): `AGENTS.md` repository workflow and matched-wrapper rules; PR `https://github.com/oculairmedia/letta-mobile/pull/1205`; commits `f4323f1e9` and `f4df8dd33`; `.omo/drafts/repair-wasm-iroh-client.md`; debugging `00-setup.md` journal contract.
  Acceptance criteria (agent-executable): capture the ID returned by `bd create` as `$BEAD_ID`, claim it, and verify `bd show "$BEAD_ID"` reports in-progress; `GIT_MASTER=1 git status --short --branch` shows only ignored/generated review artifacts; `GIT_MASTER=1 git log --oneline origin/main..HEAD --merges` prints nothing; baseline commands and Playwright console/network output are stored in `.omo/evidence/task-1-repair-wasm-iroh-client.md`.
  QA scenarios (name the exact tool + invocation): happy - build `:web:wasmJsBrowserDistribution`, serve it, and use Playwright MCP to reproduce the ALPN error; failure - verify entering the current default Iroh URL creates WebSocket/HTTP fallback requests and UI remains falsely green. Evidence `.omo/evidence/task-1-repair-wasm-iroh-client.md`.
  Commit: N | setup/evidence only

- [ ] 2. Repair the KMP/WASM target baseline without skips or behavior stubs
  What to do / Must NOT do: Start from failing `ScheduleProjectionTest.test one time schedule projection fallback to scheduledAt` and `TimelineTest.append at 2x scale keeps memory flat` under `wasmJsBrowserTest`. Make schedule display deterministic across targets and make the memory/performance assertion measure a portable invariant rather than JS heap implementation details. Audit every PR-added `wasmJsMain` actual for semantic parity; cancellation/network classification must not silently return a false success. Do not skip, disable, rename away, or platform-exclude the failing tests.
  Parallelization: Wave 1 | Blocked by: 1 | Blocks: 10, 11
  References (executor has NO interview context - be exhaustive): `android-compose/sharedLogic/build.gradle.kts:61-64`; `sharedLogic/src/commonTest/.../ScheduleProjectionTest.kt:63-76`; `sharedLogic/src/commonTest/.../TimelineTest.kt:472`; PR-added files under `sharedLogic/src/wasmJsMain`; failed CI run `31845857499` shared-multiplatform logs.
  Acceptance criteria (agent-executable): the two tests fail first for their existing reasons, then `JAVA_HOME=/usr/lib/jvm/jdk-26 ANDROID_HOME=/opt/android-sdk ./gradlew --no-daemon :sharedLogic:wasmJsBrowserTest :sharedLogic:allTests` passes with zero newly skipped tests.
  QA scenarios (name the exact tool + invocation): happy - deterministic schedule string and bounded timeline behavior pass in ChromeHeadless; failure - regression test demonstrates platform-specific numeric formatting and unportable heap probes would fail. Evidence `.omo/evidence/task-2-repair-wasm-iroh-client.txt`.
  Commit: Y | `fix(shared): make common runtime tests WASM-safe`

- [ ] 3. Implement and prove the Rust App Server frame and endpoint parsing contract
  What to do / Must NOT do: Split `native/iroh-wasm/src/lib.rs` before adding behavior so each Rust source file stays under 250 pure LOC. Add a pure frame codec with 4-byte unsigned big-endian lengths, `1 MiB` plain-frame limit, incremental/fragmented decode, multiple-frame decode, EOF-mid-frame errors, and no `frame_part` support/advertisement. Add typed endpoint input parsing that strips `iroh://`, validates the EndpointId with Iroh's parser, accepts an optional `@host:port` suffix only for input compatibility, and never turns it into HTTP/WS. Define one shared Rust ALPN constant equal to `/letta/appserver/0`. Rust treats payload JSON as opaque strings/bytes.
  Parallelization: Wave 1 | Blocked by: 1 | Blocks: 5, 7
  References (executor has NO interview context - be exhaustive): `native/iroh-wasm/src/lib.rs:43-64,79-117`; `sharedLogic/.../iroh/IrohFrameCodec.kt:7-36,52-68,126-207`; `IrohAppServerTransportAdapter.kt:83-87`; official `browser-echo/src/node.rs` at `https://github.com/n0-computer/iroh-examples/blob/main/browser-echo/src/node.rs`.
  Acceptance criteria (agent-executable): red-first Rust tests cover one frame, back-to-back frames, byte-by-byte reads, malformed/oversized length, truncated EOF, exact ALPN, valid/invalid endpoint IDs, and `node@private-host` producing only the node ID. `cargo fmt --all -- --check`, `cargo test --locked`, and `cargo clippy --all-targets --all-features -- -D warnings` pass.
  QA scenarios (name the exact tool + invocation): happy - golden bytes match the JVM codec for representative JSON; failure - raw JSON, slashless ALPN, oversized payload, and malformed ID are rejected before network I/O. Evidence `.omo/evidence/task-3-repair-wasm-iroh-client.txt`.
  Commit: Y | `fix(web): define the Iroh App Server frame contract`

- [ ] 4. Collapse the PR's UI/module scope before layering transport behavior
  What to do / Must NOT do: Audit `:shared-ui` consumers. Remove the unused desktop dependency and unused `AgentListSidebar`; if only the web host consumes the remaining Material theme/settings components, move them under `:web` and remove `:shared-ui` from settings rather than claiming desktop/web extraction. Preserve the current project Material roles and semantic typography; do not redesign. Split the 713-line `LettaWebApp.kt` into focused web shell, chat, settings, and state/controller files before adding new behavior, with every touched source file at or below 250 pure LOC.
  Parallelization: Wave 1 | Blocked by: 1 | Blocks: 9, 10
  References (executor has NO interview context - be exhaustive): `desktop/build.gradle.kts:137`; `desktop/src/main/.../DesktopDestinationSettings.kt:113`; PR `shared-ui/**`; `web/.../LettaWebApp.kt:50-713`; root `AGENTS.md` Material/design-system rules; `android-compose/README.md` module ownership.
  Acceptance criteria (agent-executable): `GIT_MASTER=1 git grep 'shared-ui'` finds only intentional declarations or none; desktop uses no dead module dependency; all modified non-generated source files are <=250 pure LOC; `:desktop:test` and `:web:compileKotlinWasmJs` pass after the move.
  QA scenarios (name the exact tool + invocation): happy - web renders the same shell/settings before transport changes; failure - module dependency audit fails if desktop retains an unused `:shared-ui` dependency or web imports a deleted component. Evidence `.omo/evidence/task-4-repair-wasm-iroh-client.txt`.
  Commit: Y | `refactor(web): narrow the WASM UI module boundary`

- [ ] 5. Replace one-shot Rust RPC with a persistent browser Iroh session
  What to do / Must NOT do: Following the official examples, expose a `wasm_bindgen` node/session object that binds one Iroh endpoint, dials by EndpointId through Iroh discovery/relay, holds one QUIC connection, opens control then stream bidi channels, finishes the stream send half, and exports independent control/stream `ReadableStream<String>` receivers through `wasm_streams`. Expose async `send_control(json)` and explicit `close()`. Keep the control send half open for sequential/concurrent commands. Close/cancel readers and endpoint deterministically. Remove production `dial_and_send`; do not build App Server JSON in Rust and do not advertise direct-address use.
  Parallelization: Wave 2 | Blocked by: 3 | Blocks: 6, 7, 8
  References (executor has NO interview context - be exhaustive): official `browser-echo/src/wasm.rs`, `browser-echo/src/node.rs`, `browser-chat/browser-wasm/src/lib.rs`, and `browser-chat/frontend/src/lib/iroh.ts`; `IrohAppServerTransport.kt:289-351`; server `IrohNodeConnection.kt:363-458`; Rust crate `Cargo.toml` and lock.
  Acceptance criteria (agent-executable): Rust/wasm tests prove one endpoint/connection is reused across two sends; a fake protocol peer records control-before-stream open order; control and stream readers each decode multiple framed messages; close terminates both streams. `cargo check --locked --target wasm32-unknown-unknown` and strict host tests/clippy pass without warnings.
  QA scenarios (name the exact tool + invocation): happy - browser bridge emits connected, control frames, stream frames, then closed; failure - ALPN mismatch, unreachable endpoint, malformed frame, and remote close produce typed error/closed events without hangs. Evidence `.omo/evidence/task-5-repair-wasm-iroh-client.txt`.
  Commit: Y | `feat(web): add persistent Iroh WASM sessions`

- [ ] 6. Make Rust-to-browser bindings deterministic Gradle inputs
  What to do / Must NOT do: Pin the Rust `wasm-bindgen` crate and matching CLI version. Add cacheable Gradle tasks under `:web` that run locked Rust tests/check, build `wasm32-unknown-unknown`, generate `--target web` bindings into `web/build/generated/iroh-wasm`, and feed that directory into WASM resources before `wasmJsBrowserDistribution`. Remove generated JS, `.d.ts`, and `.wasm` from `src/wasmJsMain/resources`; never hand-edit them. Add actionable missing-tool errors and a documented bootstrap command. A clean checkout must build without pre-existing generated assets.
  Parallelization: Wave 2 | Blocked by: 5 | Blocks: 7, 10
  References (executor has NO interview context - be exhaustive): current `web/build.gradle.kts`; generated resources under `web/src/wasmJsMain/resources/iroh`; official `browser-echo/package.json` build scripts and `browser-chat/README.md`; existing cacheable native task pattern in `desktop/build.gradle.kts:97-136`.
  Acceptance criteria (agent-executable): after deleting build outputs, `:web:wasmJsBrowserDistribution` generates `index.html`, Compose WASM assets, generated Iroh JS, and generated Iroh WASM; changing Rust source invalidates the task; no generated Iroh binary remains tracked under source resources.
  QA scenarios (name the exact tool + invocation): happy - clean production distribution loads all static assets with HTTP 200; failure - absent/mismatched wasm-bindgen CLI fails before Kotlin packaging with the exact install command. Evidence `.omo/evidence/task-6-repair-wasm-iroh-client.txt`.
  Commit: Y | `build(web): generate Iroh WASM bindings reproducibly`

- [ ] 7. Implement the Kotlin/WASM App Server transport adapter
  What to do / Must NOT do: Add an injectable typed Kotlin bridge over the generated browser session and implement `AppServerTransport` for WASM. Encode commands only with `AppServerProtocol.encodeCommand`; decode control/stream strings only with `AppServerProtocol.decodeFrame`; expose observed `isConnected`; use one generation job and close it deterministically. Reuse `DefaultAppServerClient` request correlation. Set transport-ready only after Rust reports both streams open; session/authenticated UI state remains separate. Propagate cancellation and fail pending requests on disconnect. Do not duplicate protocol serializers or parse ticket validity with regex.
  Parallelization: Wave 2 | Blocked by: 3, 5, 6 | Blocks: 8, 9, 10
  References (executor has NO interview context - be exhaustive): `AppServerTransport.kt:17-29`; `KtorAppServerWebSocketTransport.kt:47-104`; `AppServerClient.kt:170-217,267-279`; `AppServerProtocol.kt:97-113`; PR `IrohWasmBridge.kt`; new Rust session API from Todo 5.
  Acceptance criteria (agent-executable): red-first Kotlin tests with a fake bridge prove canonical auth/admin/runtime commands, control/stream demux, connected/disconnected transitions, malformed-frame survival, cancellation propagation, stale-generation rejection, and close behavior. `:sharedLogic:wasmJsBrowserTest` passes.
  QA scenarios (name the exact tool + invocation): happy - two correlated control requests resolve while a stream event is delivered; failure - disconnect completes pending requests exceptionally and late old-session frames do not reach flows. Evidence `.omo/evidence/task-7-repair-wasm-iroh-client.txt`.
  Commit: Y | `feat(shared): bind Iroh WASM to the App Server client`

- [ ] 8. Build one authenticated web session gateway for real agents, conversations, and turns
  What to do / Must NOT do: Replace `WasmAppServerClientGateway` and `WebAgentLoader` with a session factory selected strictly by URL scheme. For Iroh, create the WASM transport; for HTTP/WS, create Ktor WebSocket transport. Construct `DefaultAppServerClient`, send `Auth` before any read, and do not include `frame_part` capability. Use canonical `admin_rpc` methods/paths from existing Iroh gateways (`agent.list`, `conversation.list`, `conversation.create`, `message.list`) for both transport types. Build `AppServerRuntimeEventRouter` and `AppServerTurnEngine` for selected agent/conversation; map streamed remote frames to a minimal typed web chat model and terminal/error state. Never log full tickets, tokens, frames, agent/message bodies, or tool output.
  Parallelization: Wave 3 | Blocked by: 5, 7 | Blocks: 9, 10, 11
  References (executor has NO interview context - be exhaustive): `IrohNodeConnection.kt:416-458`; `IrohAdminRpcAgentSource.kt:134-174`; `IrohAdminRpcChatGateway.kt:152-233,265-273,313-354,416-422`; `AppServerTurnEngine.kt:676-852`; `AppServerRuntimeEventRouter`; current PR gateways under `web/.../data`.
  Acceptance criteria (agent-executable): red-first tests prove command order connect/streams/auth/admin, real roster decode, conversation reuse/create, history hydration, runtime_start/input, streamed assistant delta, terminal completion, invalid auth, and cancellation. Production code contains no direct `agent_list`, REST roster fallback, local echo, or full response-body logging.
  QA scenarios (name the exact tool + invocation): happy - fake wrapper session returns real agent/conversation data and one streamed turn; failure - invalid token and unknown admin method produce explicit typed UI errors with no fallback probes. Evidence `.omo/evidence/task-8-repair-wasm-iroh-client.txt`.
  Commit: Y | `feat(web): connect real App Server chat sessions`

- [ ] 9. Replace demo UI behavior with truthful lifecycle-driven web state
  What to do / Must NOT do: Introduce a pure reducer/controller for Unconfigured, Connecting, Authenticated, ProtocolError, Disconnected, and ClosedByUser states. Start with empty agents/messages and no network request. Settings save replaces and closes the prior generation; direct reload does not spawn detached duplicate jobs. Agent selection loads/creates its conversation and history. Send appends only the user's optimistic row, invokes the real session gateway, progressively updates one assistant row from stream events, and surfaces terminal failure. Disable send while unconfigured/connecting or while the same conversation turn is active. Keep workspace picker explicitly local/optional and do not claim files are shared with the agent.
  Parallelization: Wave 3 | Blocked by: 4, 8 | Blocks: 10, 11
  References (executor has NO interview context - be exhaustive): current `LettaWebApp.kt:63-151,289-345,490-519,610-642`; `BackendSettingsCard.kt`; project Material roles in root `AGENTS.md`; controller/session APIs from Todo 8.
  Acceptance criteria (agent-executable): pure tests prove no default network effect, truthful status, empty/error/loading/success rendering data, generation replacement cleanup, per-agent conversation state, real-send dispatch, progressive delta accumulation, terminal failure, and no stale generation mutation. `:web:wasmJsBrowserTest` and production compilation pass.
  QA scenarios (name the exact tool + invocation): happy - UI moves unconfigured -> connecting -> authenticated and renders real streamed content; failure - bad URL/token shows red error, zero agents, disabled send, and no green status/fake response. Evidence `.omo/evidence/task-9-repair-wasm-iroh-client.txt`.
  Commit: Y | `fix(web): render observed connection and chat state`

- [ ] 10. Make the repaired browser client a required, secure CI surface
  What to do / Must NOT do: Extend `.github/workflows/android.yml` or the existing changed-module policy so PR changes under `web/`, `native/iroh-wasm/`, or shared WASM sources install the pinned wasm target/bindgen tool and run locked Rust tests/check/clippy plus `:web:wasmJsBrowserDistribution` and browser tests. Keep `:sharedLogic:allTests` and `:desktop:test` required. Add policy regression tests for changed-module detection. Run Rust dependency vulnerability/license checks using available repository tooling; if unavailable, capture a documented fallback audit without weakening CI. Add secret/log tests and verify the production distribution contains one generated Iroh binding set.
  Parallelization: Wave 4 | Blocked by: 2, 4, 6, 7, 8, 9 | Blocks: 11
  References (executor has NO interview context - be exhaustive): `.github/workflows/android.yml:220-240`; `scripts/ci/changed-gradle-modules.sh`; `scripts/tests/ci-policy-scripts-test.sh`; Rust `Cargo.lock`; project required/advisory gate policy in root `AGENTS.md`.
  Acceptance criteria (agent-executable): policy regression test proves web/native changes queue the new gate; CI-equivalent local commands pass; source/console scans contain no committed backend ticket/token/private endpoint or message/frame logging; dependency audit evidence is recorded.
  QA scenarios (name the exact tool + invocation): happy - simulated web/native diff selects Rust+web checks; failure - deliberately broken Rust compile or missing generated binding makes the CI task fail. Evidence `.omo/evidence/task-10-repair-wasm-iroh-client.txt`.
  Commit: Y | `ci(web): gate the Iroh WASM distribution`

- [ ] 11. Prove the live wrapper flow, run all gates, and update PR #1205
  What to do / Must NOT do: Launch a temporary wrapper against `ws://127.0.0.1:4500` with an ephemeral port/key and `--allow-insecure-anonymous-iroh`; parse its ticket from logs without committing it. Build/serve the production web distribution and use Playwright MCP at 375x667, 768x1024, and 1280x800. Verify connect/auth, real roster, conversation selection/history, real streamed reply and terminal, invalid ticket, explicit disconnect, reconnect generation, no HTTP/WS fallback for Iroh, no sensitive console output, and cleanup. Run Rust, web, shared, desktop, Android, policy, detekt/advisory, diff/scope, and whitespace gates. Run post-implementation `review-work` and `visual-qa`; all final reviewers must approve. Commit any final focused fixes, push `HEAD:feat/wasm-iroh-web-client` with `--force-with-lease`, update PR title/body/testing/wrapper-deploy statement, confirm CI queued, add bead handoff note, and sync beads.
  Parallelization: Wave 5 | Blocked by: 2-10 | Blocks: -
  References (executor has NO interview context - be exhaustive): `/etc/meridian/run-iroh-cli.sh app-server-serve-iroh --help`; root `AGENTS.md` pre-push checklist and matched wrapper requirement; PR #1205; Playwright/debugging QA references; Todo evidence files.
  Acceptance criteria (agent-executable): exact gates pass: Rust fmt/test/clippy/wasm check; `:web:wasmJsBrowserDistribution :web:wasmJsBrowserTest`; `:sharedLogic:allTests :desktop:test`; `:app:compileRootDebugKotlin :app:testRootDebugUnitTest`; policy scripts; diff check. Playwright evidence shows a real assistant delta and terminal over Iroh. PR #1205 remains open with zero merge commits, updated body, pushed branch, and required CI queued/running. Temporary wrapper/server/browser/debug artifacts are removed per journal.
  QA scenarios (name the exact tool + invocation): happy - complete live turn over temporary Iroh wrapper at all widths; failure - wrong ALPN/ticket/token and server close show truthful errors without fallback probes or stale UI. Evidence `.omo/evidence/task-11-repair-wasm-iroh-client.md` plus Playwright trace/screenshots.
  Commit: Y | focused fixes only, then update existing PR branch with `--force-with-lease`

## Final verification wave
> Runs in parallel after ALL todos. ALL must APPROVE. Surface results and wait for the user's explicit okay before declaring complete.
- [ ] F1. Plan compliance audit: independent reviewer checks every must-have/must-not-have and evidence file against the final diff and live results.
- [ ] F2. Code quality/security review: independent reviewer checks Rust/Kotlin correctness, cancellation/resource cleanup, protocol framing, secret handling, generated-asset provenance, and <=250 pure LOC limits.
- [ ] F3. Real manual QA: independent Playwright pass on the production distribution at all three widths against the temporary real wrapper, including failure/reconnect/network assertions.
- [ ] F4. Scope fidelity: independent reviewer compares `origin/main...HEAD`, rejects unrelated shared UI/desktop/Android drift, confirms generated assets/debug evidence are untracked, and verifies PR body claims match reality.

## Commit strategy
- Rebase the existing PR head onto `origin/main` before edits; never merge main.
- Use atomic implementation+test commits in dependency order, following repository semantic style. Expected commits: shared WASM test fixes; Rust frame contract; web module boundary; persistent Rust session; generated binding build; Kotlin transport; real web session; truthful UI state; CI gate.
- Keep tests with the implementation they prove. Do not squash during development; GitHub will squash-merge after required CI passes.
- Before push, verify scope with merge-base diff and merge count, then use only `GIT_MASTER=1 git push --force-with-lease origin HEAD:feat/wasm-iroh-web-client` as explicitly approved.
- Never commit `.omo/evidence`, `.debug-journal.md`, generated build outputs, tickets, tokens, local settings, or temporary wrapper keys.

## Success criteria
- Browser production starts unconfigured and performs zero network requests until a backend is entered.
- A valid `iroh://` EndpointId connects through Iroh discovery/relay with exact ALPN, framed control+stream channels, successful auth, real agents/conversations, and a real streamed assistant turn.
- Iroh failures remain Iroh failures: no WebSocket/REST/private-network fallback probes, no fake data/replies, and no green connected status after failure.
- Reconnect/config replacement closes the previous Rust/Kotlin generation; pending work fails deterministically and stale frames cannot mutate current UI.
- Rust source is the binding source of truth; a clean build generates the deployable web distribution and CI verifies it.
- Newly activated WASM tests, Rust/web checks, sharedLogic, desktop, Android compile/unit, policy scripts, and required CI all pass without skips added to hide failures.
- Live Playwright QA passes at phone/tablet/desktop widths with sensitive data absent from console/network evidence.
- PR #1205 contains no merge-from-main commit, accurately describes the final behavior and matched-wrapper requirement, is pushed to its existing branch, and has required CI queued/running.
