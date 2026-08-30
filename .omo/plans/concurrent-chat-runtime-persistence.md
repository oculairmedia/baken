# concurrent-chat-runtime-persistence - Work Plan

## TL;DR (For humans)
<!-- Fill this LAST, after the detailed plan below is written, so it summarizes the REAL plan. -->
<!-- Plain English for a non-engineer: NO file paths, NO todo numbers, NO wave/agent/tool names. -->

**What you'll get:** Concurrent conversations will no longer wait for another conversation’s runtime audit write. Audit records will be written in ordered batches instead of one database transaction per streamed fragment.

**Why this approach:** Turn ownership remains protected exactly as it is today, while only the slow best-effort persistence work moves to one ordered background writer. This removes the measured bottleneck without weakening terminal or tool ordering.

**What it will NOT do:** It will not change timeline rendering, subscriber budgets, transport protocols, or database schema. It will not drop streaming, tool, approval, error, or terminal audit events.

**Effort:** Medium
**Risk:** High - concurrency and transaction ordering are externally observable and easy to regress.
**Decisions to sanity-check:** Runtime audit remains best-effort during process death, matching current failure semantics; batching has no timer and preserves global FIFO order.

Your next move: execute the approved plan. Full execution detail follows below.

---

> TL;DR (machine): Medium/high-risk concurrency fix: ordered async runtime-event batching, atomic outbox appendAll, deterministic regression and throughput evidence.

## Scope
### Must have
- A slow runtime-event sink for conversation A cannot prevent conversation B from reaching timeline/UI handling.
- One ordered worker preserves accepted event order across all conversations.
- `RuntimeEventOutbox.appendAll` assigns contiguous offsets and commits a batch in one transaction.
- Every tool, approval, error, stop, usage, lifecycle, and user-action event remains durable when the sink succeeds.
### Must NOT have (guardrails, anti-slop, scope boundaries)
- No coroutine-per-event persistence, timer-based batching, or timing-threshold correctness tests.
- No dropping/latest-wins coalescing in this change.
- No changes to timeline subscriber, shadow holder, telemetry, schema, or transport behavior.
- Do not touch unrelated dirty files in the original checkout.

## Verification strategy
> Zero human intervention - all verification is agent-executed.
- Test decision: TDD using kotlin.test/JUnit, kotlinx-coroutines-test, Robolectric Room tests, and focused Gradle tasks.
- Evidence: .omo/evidence/task-<N>-concurrent-chat-runtime-persistence.<ext>

## Execution strategy
### Parallel execution waves
> Target 5-8 todos per wave. Fewer than 3 (except the final) means you under-split.
Wave 1: Todo 1 characterization/red test and Todo 2 outbox batch contract tests may proceed in parallel.
Wave 2: Todo 3 implements ordered coordinator batching after Todo 1; Todo 4 implements outbox batching after Todo 2.
Wave 3: Todo 5 wires Android mapping and executes integrated regression/performance proof after Todos 3-4.

### Dependency matrix
| Todo | Depends on | Blocks | Can parallelize with |
| --- | --- | --- | --- |
| 1 | none | 3,5 | 2 |
| 2 | none | 4,5 | 1 |
| 3 | 1 | 5 | 4 |
| 4 | 2 | 5 | 3 |
| 5 | 3,4 | final wave | none |

## Todos
> Implementation + Test = ONE todo. Never separate.
<!-- APPEND TASK BATCHES BELOW THIS LINE WITH edit/apply_patch - never rewrite the headers above. -->
- [ ] 1. Pin current audit ordering and reproduce cross-conversation head-of-line blocking
  What to do / Must NOT do: In `ChatSendCoordinatorConcurrentConversationsTest`, add a baseline test that records accepted runtime-event order and a failing-first test using `CompletableDeferred` to block A’s runtime sink while asserting B reaches timeline/UI handling. Drive `handleEvent` through the real bridge collector where feasible. Do not use `delay`, wall-clock thresholds, or implementation-only mock-call assertions.
  Parallelization: Wave 1 | Blocked by: none | Blocks: 3,5
  References: `sharedLogic/src/commonMain/.../ChatSendCoordinator.kt:117-123,763-833`; `sharedLogic/src/commonTest/.../ChatSendCoordinatorConcurrentConversationsTest.kt:35-190,393-463`.
  Acceptance criteria: unchanged-code baseline passes; new regression fails because B cannot progress while A’s gate is closed; evidence records exact failing assertion.
  QA scenarios: `./gradlew --no-daemon :sharedLogic:jvmTest --tests 'com.letta.mobile.data.chat.send.ChatSendCoordinatorConcurrentConversationsTest'`; happy = baseline ordering exact; failure = B progress assertion fails before production edit. Evidence `.omo/evidence/task-1-concurrent-chat-runtime-persistence.txt`.
  Commit: N | paired with Todo 3

- [ ] 2. Define ordered atomic runtime-event batch semantics with failing tests
  What to do / Must NOT do: Add tests first for `appendAll`: empty batch performs no write, N drafts receive contiguous offsets in input order, replay returns the same order, and concurrent callers cannot collide. Cover InMemory and Room implementations. Do not add schema changes or swallow constraint failures.
  Parallelization: Wave 1 | Blocked by: none | Blocks: 4,5
  References: `core/runtime/src/commonMain/.../BackendContracts.kt:65-68`; `core/runtime/src/commonMain/.../InMemoryRuntimeEventOutbox.kt`; `core/data/src/main/.../RoomRuntimeEventOutbox.kt:26-43`; `core/data/src/main/.../RuntimeEventDao.kt:9-24`; existing outbox tests.
  Acceptance criteria: tests fail before the contract exists; binary assertions require offsets `start..start+N-1`, exact draft order, no duplicate rows, and one observable transaction path for Room.
  QA scenarios: `./gradlew --no-daemon :sharedLogic:jvmTest --tests 'com.letta.mobile.runtime.InMemoryRuntimeEventOutboxTest'` and `./gradlew --no-daemon :core:data:testDebugUnitTest --tests 'com.letta.mobile.data.local.RoomRuntimeEventOutboxTest'`; failure case uses concurrent callers and asserts no collision. Evidence `.omo/evidence/task-2-concurrent-chat-runtime-persistence.txt`.
  Commit: N | paired with Todo 4

- [x] 3. Move runtime recording to one ordered coordinator batch worker
  What to do / Must NOT do: Keep agent scoping, dedupe, conversation/run ownership, terminal fencing, and UI ownership decisions under `turnStateMutex`. Replace direct awaited runtime recording with enqueue to one coordinator-owned FIFO worker that drains all immediately available work as an ordered batch. The worker calls one suspending batch callback, survives individual sink failures, and is cancelled with coordinator scope. Do not launch one coroutine per event, introduce timer batching, or move timeline/terminal side effects.
  Parallelization: Wave 2 | Blocked by: 1 | Blocks: 5
  References: `ChatSendCoordinator.kt:68-123,763-833,835-914,925-982,1068-1140,1487-1574,1788`; safety invariant: accepted order must equal queued order.
  Acceptance criteria: Todo 1 regression turns green while existing concurrent conversation tests remain green; all event classes enqueue in the same order previously passed to `recordRuntimeEvent`; sink failure emits telemetry and later batches continue.
  QA scenarios: focused sharedLogic test command from Todo 1; cancellation/failure case blocks first sink batch, verifies B timeline progress, releases it, then asserts persisted A-before-B order. Evidence `.omo/evidence/task-3-concurrent-chat-runtime-persistence.txt`.
  Commit: Y | `perf(chat): decouple runtime audit writes from turn lock`

- [x] 4. Implement `RuntimeEventOutbox.appendAll` as one ordered transaction
  What to do / Must NOT do: Extend the common outbox contract and both implementations. Room must read the starting offset once, map drafts to consecutive envelopes, and insert all rows inside one transaction; DAO should use one batch insert. `append` delegates to `appendAll(single)` without changing callers. InMemory implementation must use its existing lock/atomic boundary once per batch.
  Parallelization: Wave 2 | Blocked by: 2 | Blocks: 5
  References: `BackendContracts.kt:65-68`; `InMemoryRuntimeEventOutbox.kt`; `RoomRuntimeEventOutbox.kt:14-43`; `RuntimeEventDao.kt:9-24`; `RuntimeEventEntity.kt:19-70`.
  Acceptance criteria: Todo 2 tests pass; sequential and concurrent batches have unique contiguous offsets; existing replay/live-flow tests pass.
  QA scenarios: focused sharedLogic and core:data commands from Todo 2; failure case injects duplicate/parallel pressure and confirms transaction failure does not partially append a batch. Evidence `.omo/evidence/task-4-concurrent-chat-runtime-persistence.txt`.
  Commit: Y | `perf(runtime): batch durable runtime event appends`

- [x] 5. Wire Android batch mapping and prove integrated throughput behavior
  What to do / Must NOT do: Change `WsChatSendCoordinator` to map ordered scoped event batches to drafts and call one runtime sink batch. Change `AdminChatSendPipeline` to call `runtimeEventOutbox.appendAll`. Preserve current best-effort failure telemetry. Add a deterministic throughput probe comparing batch transaction count and a regression that tool/approval/error/terminal drafts remain ordered and present. Do not add latest-wins coalescing.
  Parallelization: Wave 3 | Blocked by: 3,4 | Blocks: final wave
  References: `feature-chat/.../WsChatSendCoordinator.kt:169-216`; `feature-chat/.../AdminChatSendPipeline.kt:68-87`; `core/data/.../RuntimeEventMappers.kt:35-133,136-279`; review measurement in bead `letta-mobile-nc75o`.
  Acceptance criteria: one batch callback receives the accepted event sequence; one Room transaction persists each drained batch; all focused tests pass; measured batch path is materially faster than N single appends without a hard machine-specific threshold.
  QA scenarios: run focused sharedLogic/core:data/feature-chat suites; use test XML or captured stdout to record single-vs-batch transaction counts and elapsed values. Failure case includes sink exception followed by successful later batch. Evidence `.omo/evidence/task-5-concurrent-chat-runtime-persistence.txt`.
  Commit: Y | `perf(chat): persist streamed audit events in ordered batches`

## Final verification wave
> Completed directly in the root session at the user's request instead of delegating reviewers.
- [x] F1. Plan compliance audit
- [x] F2. Code quality review
- [x] F3. Real manual QA
- [x] F4. Scope fidelity

## Commit strategy
Three atomic commits: coordinator worker with its regression; outbox batch contract/implementations with tests; Android mapping/wiring plus integrated evidence. Tests stay with the behavior they prove. No commit until independent verification confirms each done claim.

## Success criteria
- Conversation B reaches timeline/UI handling while A’s runtime sink is deterministically blocked.
- Runtime audit order is unchanged, including tool, approval, error, stop, usage, and terminal events.
- Room persists an ordered draft batch in one transaction with contiguous offsets.
- Focused sharedLogic, core:data, feature-chat, app compile/unit, and shared multiplatform gates pass.
- No unrelated dirty-worktree files are modified and every temporary QA artifact is removed or retained only under `.omo/evidence`.
