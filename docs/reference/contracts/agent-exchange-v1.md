# Agent exchange v1

## Scope

`agent-exchange-v1` is the host-to-client projection of one `SendAgentMessage`
exchange. It is an evidence-only ledger for the exact public message supplied to
the tool and the correlated reply. It is not a transcript export, a model event
stream, or a replacement for `IrohAgentMessageRouter`.

This contract applies only when the host can associate an outgoing
`SendAgentMessage` call with its originating chat task. The host creates one
exchange per originating task, not per recipient. Thus two concurrent tasks sent
to the same recipient have distinct `exchange_id` values and destination
conversations.

## Privacy boundary

The record contains only:

- caller-provided sender and recipient addresses;
- the exact ordered `message` arguments supplied to `SendAgentMessage`;
- the resolved, authorized destination conversation;
- status transitions backed by a host receipt or observed runtime event; and
- the recipient's public reply message, if correlated.

It MUST NOT contain private reasoning, tool arguments other than the outgoing
message, system prompts, unrelated conversation history, or inferred state.
Unknown fields MUST be ignored by clients.

## Wire shape

```json
{
  "version": 1,
  "exchange_id": "ax_01J...",
  "origin": {
    "chat_task_id": "task_01J...",
    "sender": { "agent_id": "agent-sender", "conversation_id": "conv-origin" }
  },
  "recipient": { "agent_id": "agent-recipient" },
  "destination": {
    "conversation_id": "conv-destination",
    "authorized": true
  },
  "state": "sent",
  "rounds": [
    {
      "round_id": "ar_01J...",
      "outgoing": { "message": "Exact SendAgentMessage argument" },
      "state": "sent",
      "events": [
        { "sequence": 1, "state": "queued", "at": "2026-12-12T06:22:02.000Z", "evidence": "local_busy_receipt" },
        { "sequence": 2, "state": "sent", "at": "2026-12-12T06:22:03.000Z", "evidence": "local_child_started" }
      ]
    }
  ]
}
```

Required fields are `version`, `exchange_id`, `origin.chat_task_id`,
`origin.sender`, `recipient`, `destination.conversation_id`,
`destination.authorized`, `rounds`, and `state`. Each round requires `round_id`,
`outgoing.message`, and `state`; its `events` is ordered by `sequence`. An event
is immutable once published. Timestamps are RFC 3339 UTC strings when known.
Omit an unknown timestamp rather than inventing one.

`exchange_id` is opaque, stable for the lifetime of the originating task/recipient
pair, and must not encode message content. `chat_task_id` is host-local correlation
data; it is not a recipient address.

An exchange is an expandable container of ordered **rounds**, not a single
request/reply pair. Each outgoing send allocates one opaque `round_id`; the round
contains that send's exact public message, evidence transitions, and at most one
public final reply. A round that reaches `replied` is complete, but the exchange is
not closed: a later follow-up from the same originating task to the same recipient
allocates a new round under the same exchange and reuses the stored destination.

```json
{
  "rounds": [
    {
      "round_id": "ar_01J...",
      "outgoing": { "message": "Exact SendAgentMessage argument" },
      "state": "replied",
      "reply": { "message": "first public reply" }
    },
    {
      "round_id": "ar_01K...",
      "outgoing": { "message": "follow-up argument" },
      "state": "working"
    }
  ]
}
```

Round ids, not `exchange_id`, correlate reply evidence. A reply MUST match both its
`round_id` and the exchange's stored sender/recipient/destination addresses.

## States and evidence

The terminal states are `replied` and `failed`. The nonterminal states are
`queued`, `sent`, `received`, and `working`.

| State | Meaning | Required evidence |
| --- | --- | --- |
| `queued` | Delivery is accepted but waits behind an active destination turn. | Local busy receipt or remote queue receipt. |
| `sent` | The projection of the native local `spawned` receipt, or an accepted remote submission receipt. | Native `spawned` plus `local_child_started`, or accepted remote receipt. |
| `received` | The authorized destination runtime accepted the correlated input. | Runtime input acceptance event. |
| `working` | The destination began the correlated turn. | Runtime task/turn-start event. |
| `replied` | The destination emitted the correlated public final reply. | Final public reply event. |
| `failed` | Submission, destination authorization, child start, or correlated turn failed. | Error/terminal failure receipt or event. |

The host MUST NOT synthesize `received`, `working`, or `replied` from elapsed
time, process liveness, or an unrelated destination event. A native local `spawned` receipt is mapped to projection state `sent` without
rewriting the native receipt status. A `queued` local receipt is evidence only
that the destination was busy at sampling time; it does not itself prove eventual
delivery.

`failed` includes a stable `failure` object:

```json
{ "code": "submission_failed", "message": "safe public error text" }
```

No error detail may disclose private reasoning or unrelated history.

## Correlation and routing rules

1. Create an exchange before submission only after validating the sender and
   resolving an authorized destination. A resolution failure creates no visible
   exchange unless it can be safely attributed to the originating task, in which
   case publish only `failed` with the validated addresses.
2. The tuple `(origin.chat_task_id, recipient.agent_id)` owns one exchange.
   Follow-up sends from that same task to that recipient MUST reuse its
   `exchange_id` and its already-authorized destination conversation, even after
   an earlier round reached `replied`. Each follow-up receives a new `round_id`.
3. A different originating task MUST receive a new exchange and destination
   conversation, even for the same recipient. Never select a recipient-wide
   "last" or inbox conversation for a task-correlated exchange.
4. Every follow-up MUST target the stored destination conversation, and the host
   MUST verify it remains authorized for that exchange before sending.
5. Match an inbound reply only when its explicit correlation identifies an open
   `round_id` and its sender/destination addresses match the stored exchange. A
   reply with no correlation, mismatched addresses, an unknown round, or an
   already-replied round is stale and MUST NOT alter any exchange.
6. Delivery and reply events are idempotent by an event identity supplied by the
   host runtime. Replaying the same observation MUST NOT add a second event or
   a second reply.
7. Replies may arrive out of order across exchanges and across rounds. Ordering
   is per exchange by round creation and per round by event sequence; clients
   MUST NOT infer correlation from timestamps.

The reply extension is permitted only for `replied` and belongs to its round:

```json
{
  "round_id": "ar_01J...",
  "reply": {
    "message": "recipient public final reply",
    "sender": { "agent_id": "agent-recipient", "conversation_id": "conv-destination" }
  }
}
```

A reply is the final public text only. Reasoning deltas and intermediate tool
output are never exchange replies. The client renders all completed rounds and
their replies under the one expandable exchange; it must not collapse a later
follow-up into a new exchange solely because the previous round was `replied`.

## Relationship to Iroh routing

`IrohAgentMessageRouter` is a separate recipient-side transport/router. It
chooses or creates recipient conversations for authenticated Iroh messages,
enforces lane and duplicate rules, and can queue a busy destination. It does not
supply host task correlation and MUST NOT be used as an exchange ledger or as a
recipient-wide routing cache.

The Letta 0.34.70 local `SendAgentMessage` path instead resolves an authorized
destination, builds a local `letta --backend local -p --conv <destination>`
child, and reports a local receipt. The child writes the destination transcript;
it does not natively return a correlated reply to the originating tool call. The
actual host evidence source for recipient runtime output is the durable
`FeedJournalStore` route: `ServerStartedTurnRelay` opens a journal writer for
server-started destination work, records observed stream deltas, and closes it
from observed terminal frames; `FeedRoutes` exposes this journal through
`feed.subscribe` and `FeedPusher` pushes `feed_delta`. The host projection must
correlate a destination feed turn to an open exchange round before publishing a
reply; it may not scan an in-memory helper or a recipient-wide transcript.

## Origin feed binding

Publish a `FeedDelta` with kind `agent_exchange_v1` in the origin agent and
conversation journal. `turn` is the originating turn; `payload` is the full
exchange object directly, not a string or runtime frame. The shared wire fixture
is `fixtures/agent-exchange-v1/replay.json` at `feed_entry`, where `payload_ref`
is a fixture-only JSON pointer replaced by its target as `payload` before use.
Use normal journal epoch and sequence ordering. Reject a sender scope mismatch.
Reset on the first snapshot page; upsert by exchange ID on subsequent pages,
replay and live delivery. Completed rounds remain immutable by round ID.
Never settle a round from destination identity alone: require its explicit
client message ID and matching destination agent and conversation.

## Replay fixture

`fixtures/agent-exchange-v1/replay.json` is normative. A compliant host reducer
must reproduce each fixture's `expected` exchange projection exactly, preserving
one exchange per origin task/recipient, destination reuse for same-task follow-ups
after a completed round, separate concurrent same-recipient tasks, out-of-order
replies, stale first-round reply rejection, and idempotency under duplicate replay
observations.
