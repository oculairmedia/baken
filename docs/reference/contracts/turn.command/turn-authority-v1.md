# Turn authority v1: letta-mobile-p3hlw

Letta Code App Server (AS) decides, the host records, apps display. Replaces active-turn-v1; overrides conflicting conversation-feed-v1 and feed.subscribe/feed-v1 rules. Ship matched builds only. Each slice replaces its predecessor for that operation, never shadows or falls back. Upgrade checks one path on Android, desktop and web and preserves stored history, memory and pairing; rebuild only disposable projections.

[Wire examples and required tests](turn-authority-v1.json) use symbolic IDs. [Deletion inventory](turn-authority-inventory.json). Run each slice's scenarios against patched AS, real wrapper and two paired apps A/B, then repeat with the same host module embedded on phone. These are acceptance criteria, not results.

## 1. Stop the displayed turn

- App captures canonical agent/conversation and AS `turn_id` from patch 9939a106a8 at display time. Carry it unchanged as `turn` through authenticated `admin_rpc` method `turn.command` to AS abort `turn_id`. Never substitute the latest turn, run or a host ID. Without identity, resync instead of aborting. Replace nullable/run aborts in AppServerRunControls, DesktopAppServerChatGateway, VoiceTurns (including barge-in) and AppServerTurnLedger. **RunReuse**.
- `stop` is the only implemented operation in this slice. The JSON's `planned_examples` are for later slices.
- The outer RPC echoes the outer request ID. Invalid input (such as `invalid_turn`) or a scope/write permission refusal is an outer RPC failure: `success: false` with `error` and no command `key`.
- A valid Stop returns an outer RPC success with a result containing the command `key` and status: `accepted` means AS accepted, not finished; `rejected` carries a code (including `unsupported` when the current AS connection does not advertise boolean `capabilities.turn_authority_v1: true`); uncertain delivery is `pending`, refresh state. The host correlates AS replies by connection generation, scope, method and request ID. No cached Stop answer. **ReplyIsolation, Upgrade**.
- AS compares the active turn before any cancellation, pause, interrupt or call rejection. Mismatch returns `stale_turn` at RPC boundary. Block if AS cannot distinguish it; never emulate with check then abort. Host only forwards. Delete AppServerQueueHygiene and post-Stop cleanup, including local clears, queue removal and resume. Keep refusal resend until slice 3. **LateStop**.
- Host and app key unsettled rows by scope/turn, approvals and device calls by scope/turn/call. Track queued inputs by scope/client message ID before consumption, then bind to consuming turn (possibly many inputs). Project AS pause per queued item, attributable to the stopping turn when known, never a conversation latch. Only matching evidence changes these records; closing T cannot clear U or pending inputs. **LateStop, Queue, Calls**.

Gate implementation on real AS stale, duplicate and crash probes. Then verify both screens and capture AS frames:

1. **LateStop**: A starts T, approval moves r1 to r2. B stops from r1. Expect cancellation and one `turn_finished`. Resume, start U with approval and queued input. Replay Stop(T) with original and fresh keys. Both stale; no interrupt, U still running, approval pending, queue unchanged and unpaused.
2. **RunReuse**: finish U, restart AS, start V reusing `local-run-1`. Stop(T) and Stop(U) are stale. V finishes normally.
3. Separate trials: **DoubleStop** stops V twice during cancellation; **CrashClose** kills AS after outcome persistence before delivery. Recover by AS turn ID. One logical close on both screens, no duplicate settlement.

People can stop a continuing answer without stopping the next one.

**Release condition:** Ship this host and the new Android, desktop and web clients together. A fallback `turn_finished` omits `turn_id` when no App Server identity was observed. Installed clients (including e2d3db112d and 2ddf805964) require the field. Only `update_loop_status` and matching `turn_finished` establish Stop authority; never use a stream delta or timeline row id.

On the host-to-viewer stream, an `update_loop_status` with `loop_status.status = "UNKNOWN"` and no turn id invalidates Stop authority. It is neither idle nor a terminal. Reconnect and uncertain lifecycle evidence require a fresh App Server status before Stop becomes available again.

## 2. Record turns without viewers

**Discovery, CrashClose**: host subscribes by scoped sync at boot and reconnect for every journal and schedule target, and before enabling new targets. Serialize feed writes per scope. Attach stable terminal consumer ID to host inputs; ACK only after durable commit. Backfill missed stored transcript by message ID. Open on AS start or active sync, never admission. Only matching parent terminal or recorded outcome closes once. Replace inferred closes and `closeOrphaned`: confirmed idle or new turn supersedes old, settling its rows with unknown outcome until matched evidence arrives. Schedule offline and reopen later: the answer appears once.

**Loss**: on listener loss host shows unknown, fences old frames, syncs queue, activity and calls, requests interrupted-turn resume via ReconnectCoordinator and re-registers tools. Treat disconnected listener calls as void; never replay uncertain device work. Test wrapper-only loss with AS alive and managed shutdown killing AS. People see reconnecting, not a fabricated finish.

## 3. Send and queue through host

**FinishRace, Queue**: replace direct sends (including voice), busy checks, #3261/#3262 refusal resend and local queue drivers. Host passes stable send key as client message ID, preserving A2A sender format. AS alone admits and queues. Send around terminal commit: no busy refusal or duplicate. A new send resumes paused inputs. Resume explicitly or remove by stable client message ID only; require AS-safe targeting before exposing removal (pinned `item_id` alone may be reused). No promotion, move or edit. Restart may lose pause; display actual AS state. People can keep typing while an answer ends.

**Upload**: host accepts authenticated `attachment.upload` chunks (scope, upload ID, offset, bytes, final; frames below 1 MiB), returning a scoped attachment ID on completion. Validate ownership at send; derive allowlist, client preferences and interactive exclusions from conversation and source policy. Verify large attachment delivery and voice exclusions.

## 4. Resolve calls once

**Calls, Loss**: replace direct approval and tool replies. Host routes authorized decisions including automatic ones; only designated device gets private payload and may answer. AS accepts first matching outstanding turn/call only. Race two approvals and deliver disconnected device reply during successor: one decision, stale reply rejected, no obsolete prompt. Keep dispatcher, registry and configuration commands.

## 5. Display the feed only

**Gap, Upgrade**: remove hostless sessions, parallel streams and timeline repair/merge. Apps page and follow feed.subscribe with existing cursor, retention and access checks. Host applies late text to its identified historical row without reopening; repair ambiguous gaps from stored messages, never attach to successor. Host owes a resync marker on drain after any dropped push or disconnects viewer; app resyncs on local overflow too. Drop final close with no subsequent traffic: both screens still show complete settled text. Verify revoked access and populated-store upgrade before shipping.
