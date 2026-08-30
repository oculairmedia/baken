---
slug: concurrent-chat-runtime-persistence
status: approved
intent: clear
pending-action: write .omo/plans/concurrent-chat-runtime-persistence.md
approach: Keep turn identity decisions under ChatSendCoordinator.turnStateMutex, enqueue already-scoped runtime-event work to one ordered batch worker, persist draft batches in one Room transaction, and leave timeline/terminal ordering unchanged.
---

# Draft: concurrent-chat-runtime-persistence

## Components (topology ledger)
<!-- Lock the SHAPE before depth. One row per top-level component that can succeed or fail independently. -->
1 | Coordinator runtime recording no longer blocks unrelated conversations | active | ChatSendCoordinator.kt:763-833
2 | Runtime outbox supports ordered atomic batches | active | RoomRuntimeEventOutbox.kt:26-43
3 | Existing turn/tool/terminal audit order remains intact | active | RuntimeEventMappers.kt:35-133
4 | Deterministic concurrency and throughput evidence | active | ChatSendCoordinatorConcurrentConversationsTest.kt

## Open assumptions (announced defaults)
<!-- Record any default you adopt instead of asking, so the user can veto it at the gate. -->
Durability window | Runtime recording remains best-effort and may be lost on process death before the async worker commits | existing sink already swallows failures; avoid a schema/staging migration in this focused fix | yes
Batching | one global FIFO worker batches immediately available events, with no timer delay | preserves global acceptance order and avoids flaky clock semantics | yes
Coalescing | batch only in this change; do not drop or latest-wins coalesce any event class | safest interpretation of “batched/coalesced” and preserves every audit event | yes
Timeline ingest | leave timeline and cursor persistence ordering unchanged | isolates the measured Room runtime-event bottleneck; subscriber redesign is tracked separately | yes

## Findings (cited - path:lines)
ChatSendCoordinator holds turnStateMutex around recordRuntimeEvent and timeline ingest: sharedLogic/.../ChatSendCoordinator.kt:763-833.
AdminChatSendPipeline appends each mapped draft separately: feature-chat/.../AdminChatSendPipeline.kt:84-86.
RoomRuntimeEventOutbox opens one transaction and queries maxOffset for every draft: core/data/.../RoomRuntimeEventOutbox.kt:26-43.
Directional probe measured 500 appends at 4.839s under Robolectric; review evidence is stored in bead letta-mobile-nc75o.

## Decisions (with rationale)
Use a coordinator-owned single FIFO runtime-recording worker so handleEvent can release turnStateMutex without unordered launch-per-event writes.
Batch all immediately queued event records in acceptance order and map them to RuntimeEventDrafts before one RuntimeEventOutbox.appendAll transaction.
Never drop/coalesce tool, approval, error, usage, stop, lifecycle, or user-action events.
Use CompletableDeferred gates and event-order assertions, not elapsed-time thresholds, for concurrency correctness.

## Scope IN
ChatSendCoordinator runtime-recording dispatch; WsChatSendCoordinator batch mapping; RuntimeEventOutbox batch contract and Room/InMemory implementations; deterministic tests and a focused benchmark/probe.

## Scope OUT (Must NOT have)
No timeline subscriber budgeting, shadow holder removal, telemetry-ring redesign, schema migration, process-death staging, or broad terminal/timeline refactor.
No unordered launch-per-event persistence and no mixed-event drop policy.

## Open questions
None. The user’s “start working” approved plan generation and execution.

## Approval gate
status: approved-by-start-work-bootstrap
<!-- When exploration is exhausted and unknowns are answered, set status: awaiting-approval. -->
<!-- That durable record is the loop guard: on a later turn read it and resume at the gate instead of re-running exploration. -->
