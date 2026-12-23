# Turn authority v1: letta-mobile-p3hlw

Matched release, 2026-12-23. Replaces active-turn-v1 and overrides conversation-feed-v1 and feed.subscribe/feed-v1 wherever inconsistent. No feature discovery, fallback, shadow reader or old protocol. Preserve history, memory and pairing stores untouched; rebuild disposable projections. [Wire examples and tests](turn-authority-v1.json) use symbolic IDs. [Removal map](turn-authority-inventory.json).

## One writer

App Server (AS) alone decides activity and owns the durable FIFO, including scheduled and third-party inputs. Host keeps one independent listener and serialized journal writer per canonical agent/conversation, even with zero viewers. Phone-only embeds exactly that module with local authenticated RPC and persistent files. No progress promised while suspended.

Persist an immutable mapping from AS durable parent token to random host UUIDv4 `turn` before publishing; collision check against retained ID tombstones. Never derive it from run, command, connection or cursor. One parent may consume many inputs and runs. Fence incoming frames by listener generation and ordered AS revision; discard duplicates, resnapshot on loss. Host reducer:

| AS evidence | Atomic journal effect |
|---|---|
| Parent starts or active snapshot (any origin) | Bind once, `turn_open` with origin device/server and consumed keys, or `authority:running` on confirming existing binding. No open from input acceptance. |
| Parent content, child content | `stream_delta` under binding; namespace children by child ID, never let child status or finish change parent. |
| Queue or pending calls change | Replace `queue` (full ordered revision, pause bit, durable attachment references); upsert `action` by turn/call. No local drain. |
| Matching parent `turn_finished` | Flush text, settle in place, `turn_closed` once with terminal_observed true and AS reason, retire actions; ACK after durable commit. Late replay cannot displace successor. |
| Boot, listener loss, gap, silent watchdog | `authority:unknown` retaining last binding; reconnect and request scoped current parent, queue, calls, dispositions and missed terminals at one revision then tail after it. No timeout abort or invented finish. |
| AS confirms idle or different parent without prior finish | `authority:idle` or new open with `supersedes` old ID, clear old controls, leave outcome unknown. Accept later matched historical finish. |

Without authoritative readback, activity, outcome and in-flight effects may all be unknown. Show reconnecting, not busy/idle or remote ownership. Retry sync with capped backoff. Never infer from missing rows, elapsed time or run lists.

## Commands

Authenticated admin_rpc `turn.command`; require write permission and re-resolve agent/scope on every invocation including retries. Preserve feed read checks on every push, page and blob. Params as fixture, no extra fields. Every response echoes **this invocation's** outer request ID, never the AS request ID. Match AS replies by generation, scope, method and independent request ID; ignore mismatch.

Persist intent before forwarding, indexed by host, scope, authenticated principal and random client UUID key. Bind canonical params; same key different body rejects `key_conflict`. Pass stable unique intent ID to AS. AS must durably deduplicate effects and expose disposition across crashes; replay only with same ID. Serialize identical retries. Retain final receipts and key fingerprints beyond journal compaction for host lifetime.

| op | AS atomic precondition and effect |
|---|---|
| send | Capture scope, text and uploaded attachment IDs. Admit durably even while finishing or paused; run when eligible. No busy rejection. |
| stop | Compare mapped parent token at cancellation, never run ID; request cancellation and pause queue. Not a terminal. |
| remove / edit / move | Compare queue revision and pending item. Delete, replace text preserving attachments, or reposition at zero-based index. |
| resume / send_now | Unpause FIFO / compare revision, item and expected parent (null means idle), promote to front, interrupt that parent if present, unpause and dispatch only when eligible. |
| approve / tool_result | Compare parent and outstanding call; first authorized decision wins. Enforce policy including host auto-approval through same operation. Only designated paired device may answer device call. |

Result `accepted` + commit cursor means AS committed operation, not turn completion. Journal receipt and resulting projections before answering (cursor may remain unchanged for no visible effect). `rejected` + code `invalid`, `forbidden`, `key_conflict`, `stale_turn`, `stale_queue`, `stale_call`, `capacity` or `denied` means no effect for this attempt. `pending` means unresolved, never resend under fresh key. Lost answer: resubscribe and retry identical params; host independently resolves intents on boot. Return frozen final result even across epoch change. Client death requires no outbox: inspect queue and consumed keys on rejoin; an unsent draft is not guaranteed.

## Projection

Keep feed.subscribe/FeedPage, feed_delta, epoch, noncontiguous seq, resync, paging, size and retention rules. Add fixture entry kinds; null turn for conversation events. Every snapshot starts with pinned current authority, queue, outstanding actions and active rows at a consistent cut (materialize as ordered entries under fresh epoch on rebuild); page to cut before swapping, buffer newer push. Never evict live state or receipts with replay history; refuse new admissions before exhausting reserved storage. Keep frames below 1 MiB via pointers and authenticated chunk reads. No idle deltas.

- Commit then push first text immediately; coalesce subsequent cumulative text at most 32 ms, flush before controls. Stable logical row IDs, one in-place settle. Older history only before feed boundary; no message.list repair or optimistic rows. Keep draft until observed admission; clear only matching draft version.
- Redact device call body for other viewers at same seq. Persist target, deadline and call ID. On expiry submit error once to AS; never reassign an uncertain side effect. Device deduplicates execution by call ID. Approval remains pending until AS resolution.
- Voice live audio, VAD and playback stay local; finalized utterance uses send, barge-in uses stop, speak only new feed text once per logical sentence, not replay. See sharedLogic commonMain data/voice/pipeline/HostTurns.kt:152 and :171 for stream/playback bookkeeping.
- Run on: a request made while a turn runs is accepted and waits in the conversation like a queued message, with remove and send now (send now stops the turn first). Migration starts only once AS confirms idle, queue empty, no actions or unresolved intents. Freeze source admissions including schedules, fence old writer durably before target activation, transfer receipt/binding ledger and history reference, rotate epoch, reauthorize target. On uncertain handoff stay frozen; never run both.

## Evidence and release blockers

Pinned run-on-phone-proof android-compose/build/pinned/runtime/node_modules/@letta-ai/letta-code/letta.js, not a claim about other builds:

| Lines | Use and limitation |
|---|---|
| 198111, 198158, 198277-285; 516124-144 | Processing and active runs are diagnostics; losing listener can request transport cancellation and reject calls. Reconcile, do not assume survival. |
| 503486-497, 520838, 531059-64 | Terminal, ACK and recovered terminal (different ID construction). Require durable correlation before joining recovered events. |
| 520047-59, 529998-530041 | Stale run guard, queue pause and echoed request ID. Omitting run alone cannot fence successor. |
| 528459-66, 318736-68, 527626-48 | Input disposition, bounded queue display, remove/resume replies. Never round-trip truncated text for editing. |

Inference: these signals alone do not prove atomic parent fencing, complete external-start discovery, durable idempotent queue mutations or consistent recovery. Probe pinned AS first, including full item fetch, kill after commit before reply, and schedule while disconnected. Require missing guarantees upstream (durable parent token, scoped revision snapshot/tail, conditional abort, queue CAS and receipt lookup) before cutover; no guessed adapter behavior or bundle rewrite.

## Two buildable slices

1. **Start now: journal identity/storage.** Worker A owns node/iroh/feed store, codec and compaction; remove orphan-as-terminal (FeedLogEditor.kt:75-83), replace with durable unresolved binding. B owns common feed wire/checkpoint and fixture tests. C owns AS contract probes. Compile shared targets and pass journal restart, truncation and replay tests; do not ship intermediate build. Land held-turn-refusal and late-stop before touching their seams.
2. **Atomic cutover after probes pass.** A owns runtime and node/iroh host reducer, AS operations and local placement. B owns transport/iroh, feed/client and platform session adapters. C owns chat/send, UI, voice and platform controllers. Agree RPC types in slice 1; merge together, delete inventory targets and their helper-only callers, feature gates and stale tests. Compile Android, desktop, Wasm and iOS, run shared, platform, wrapper and architecture suites; ship together.

Release gate: run all six named fixture scenarios through real paired clients, Iroh wrapper, journal and pinned AS (fault injection only at boundaries), repeat through phone placement. Assert RPC correlation and both feed projections. Also test external start, child finish, expired device, concurrent approval, replay during voice, migration fencing, no idle traffic, one settle, scoped revocation and unchanged stored history/memory/pairing. Compare Pixel 2 XL cold start and settle redraws before/after.

Owner policy, settled 2026-12-21 (letta-mobile-b0ftv): Run on is never greyed out mid-run; it queues. Estimate net 4-5k production lines removed (8,043 physical lines in inventory definition files at baseline, less retained helpers and new code; excludes upstream changes).
