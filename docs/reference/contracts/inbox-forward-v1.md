# Inbox-to-home forward provenance v1

Status: SPECIFIED — NOT IMPLEMENTED. This is the missing contract behind the
`"from <sender> via inbox"` rule in [Conversation lanes v1](conversation-lanes-v1.md).
It does not change the current protocol or UI.

## Goal and boundary

An agent may deliberately copy a human-facing summary of one received inbox
message into its own `home` conversation. The resulting **assistant** message
must carry a durable, machine-readable reference to the exact inbox message
and original sending agent. A client can then render `from <sender> via inbox`
without guessing from the home-message body or its position in a timeline.

This is not general cross-conversation quoting, an automatic inbox relay, or a
way for an arbitrary caller to write an assistant message. It does not change
the lane-routing rules: outside senders still cannot target `home`.

## Producer

The producer is a future `inbox_forward` external tool, invoked by the
recipient agent while it is running in its inbox. The agent supplies the
human-facing `body`; the wrapper binds the caller identity, verifies the inbox
source, and writes the home assistant row. The wrapper MUST NOT infer a
forward from ordinary assistant text, a matching body, message order, or an
`agent_message_send` call.

The prospective request shape is:

```json
{
  "forward_id": "fwd-8e8172d2-5b2b-4d19-814d-11a3615344f5",
  "source_conversation_id": "conv-pm-inbox",
  "source_message_id": "msg-inbox-014",
  "body": "Meridian reports that the deploy is complete."
}
```

`forward_id` is a non-empty, caller-stable opaque identifier for one intended
write. It is the retry/idempotency key, not a message id and not derived from
body text. `source_message_id` is the persisted inbox message/server id. The
future tool surface must make this selected id available as structured runtime
context; it must not expose it by appending a marker to the message body.

The request deliberately has no `sender_agent_id`, home conversation id, or
forwarding agent id field. Those are host-derived facts, never caller claims.

## Authorisation and source validation

Before a write, the host MUST establish all of the following from durable host
state. Any failure returns the stated typed failure and writes neither a home
message nor forward provenance.

| Check | Required result | Failure code |
| --- | --- | --- |
| Caller binding | The external-tool call is bound to an authenticated active runtime; `runtime.agentId` is the forwarding agent. | `caller_unbound` |
| Current lane | `runtime.conversationId` equals `source_conversation_id`, belongs to that agent, and has exactly the `lane:inbox` tag. | `source_not_current_inbox` |
| Source row | `source_message_id` resolves in that inbox to a persisted `user` message. | `source_message_not_found` or `source_not_user_message` |
| A2A identity | The source row has a durable, wrapper-only `verified A2A ingress` attestation, its `client_message_id` exactly decodes through `AgentMessageClientId`, and the decoded recipient equals `runtime.agentId`. | `source_unverified`, `source_not_a2a`, or `source_recipient_mismatch` |
| Home target | Exactly one conversation for `runtime.agentId` has `lane:home`; it is the target. The tool never creates home. | `home_not_found` or `home_ambiguous` |
| Input | `forward_id` and `body` are non-blank and within the host's normal assistant-message limits. | `invalid_forward_request` |

The host derives the original sender only from the decoded
`AgentMessageClientId.fromAgentId`, the original A2A message id only from its
decoded `msgId`, and the recipient only from the caller-bound runtime. It MUST
not parse the source body, an A2A envelope in the body, display names, or
caller-provided metadata. A structurally valid A2A id for another recipient is
forged for this operation and is rejected.

`AgentMessageClientId` is a versioned structural codec, not a signature. The
ingress attestation is therefore mandatory: it may be set only after the A2A
receiver has authenticated the dialing peer as the claimed sender, and never
when its observe-mode fallback allowed an unverified sender. The current
receive path does not persist this attestation, so it is a prerequisite for
implementation; decoding an old row alone is insufficient authority to
attribute a new home message.

## Durable row and typed provenance

On success, the host atomically persists one `assistant` message in the
resolved home conversation and an `AgentMessageProvenance` extension on that
same message. This is an extension of the existing typed provenance path, not
a second UI-only field or a body convention:

```text
AgentMessageProvenance
  kind = FORWARDED_INBOX
  direction = INBOUND                 # the cited A2A message's direction
  fromAgentId = source sender agent id
  toAgentId = forwarding/home agent id
  msgId = source A2A message id
  inboxForward = InboxForwardReference(
    version = 1,
    forwardId,
    sourceConversationId,
    sourceMessageId,
    sourceClientMessageId,
    sourceSenderAgentId,
    sourceRecipientAgentId,
    homeConversationId,
    forwardingAgentId,
  )
```

`sourceClientMessageId` is retained verbatim so a reader can re-decode the
existing `AgentMessageClientId` and check that its sender, recipient, and A2A
message id agree with the copied typed fields. `sourceSenderAgentId` is a
stable id, never a display name. Display-name lookup remains a presentation
concern.

The assistant content is the agent-provided `body`; it is not a copy of the
source body and is never used to create or validate provenance. A future
`AgentMessageKind.FORWARDED_INBOX` (or equivalent typed variant) is required;
an ordinary direct A2A message remains `DIRECT_MESSAGE`.

The operation returns, after the durable commit:

```json
{
  "ok": true,
  "forward_id": "fwd-8e8172d2-5b2b-4d19-814d-11a3615344f5",
  "home_conversation_id": "conv-pm-home",
  "home_message_id": "msg-home-091",
  "agent_message_provenance": { "kind": "forwarded_inbox", "version": 1 }
}
```

The response's abbreviated object is informational. The complete typed
provenance on the persisted message is the source of truth.

## Idempotency and ordering

The durable uniqueness key is `(forwarding_agent_id, forward_id)`. It covers
the assistant row and its provenance in one transaction.

- A retry with an identical canonical request returns the original
  `home_message_id` and provenance and writes no second row.
- Reusing the key with a different source reference, home target, or body is
  `idempotency_conflict` and writes nothing.
- Concurrent attempts with the same key have the same result as one request;
  exactly one home assistant row exists.
- Validation failures reserve no key. A crash after the commit but before the
  tool response is retried through the committed key and returns that one row.

The tool response is not proof that a live event was observed. Publication may
be retried, but every live or replayed event for this row must have the same
`home_message_id`, `forward_id`, and provenance object.

## Live and history carriage

The host must carry the complete `AgentMessageProvenance` extension on both:

1. the normal live assistant-message frame for `home_message_id`; and
2. the persisted message returned by normal home conversation history.

The two serializations are field-for-field identical after transport decoding.
They are part of the assistant message's durable metadata, not a wrapper cache
or a side table that history cannot recover. A live frame cannot omit the
object pending a later enrichment, and history cannot replace it with a text
annotation.

The future timeline adapter maps that typed metadata to
`UiMessage.agentMessageProvenance` for an assistant row with
`FORWARDED_INBOX`. This is the intentional exception to the current projector,
which calls `AgentMessageProvenanceProjection.projectInbound` only for
user-role rows. The shared UI renders exactly:

```text
from <resolved source sender label> via inbox
```

An ordinary home assistant message has no `inboxForward` provenance and no
line, even if its body says `from Meridian via inbox` or exactly copies a
source message.

## Safe read behaviour

Readers must fail closed. They render the assistant content normally but show
no forward-provenance line when any of the following is true:

- `kind`, version, source conversation id, source message id, sender,
  recipient, A2A message id, or `forward_id` is absent or malformed;
- `sourceClientMessageId` does not decode with `AgentMessageClientId` or does
  not agree with the copied sender, recipient, and A2A message id;
- the recipient/forwarding agent does not equal the home message's owning
  agent; or
- the message has no typed forward metadata at all.

Read-time rendering does not search the timeline for a similar body and does
not query for a nearby inbox message. A source that was validated and persisted
at write time may later be unavailable to navigation; its immutable, complete
reference remains renderable. An unknown or corrupted reference that never
passed validation is never attributed.

## Required implementation work (not part of this change)

This protocol is **not implemented**. The current receive path only writes an
inbound user message through `A2aWiring.inputOnConversation`, using
`AppServerInputMessage.clientMessageId`; it also does not persist the verified
A2A-ingress attestation required above. The current input model has no means to
attach typed provenance to a generated assistant row. The current timeline
projector consequently exposes inbound provenance only for user-role messages.

Implementation therefore requires authenticated-ingress attestation, a matched
App Server/wrapper message-metadata write and live/history frame extension, the
authenticated `inbox_forward` tool, the shared typed provenance/projector
change, and shared UI rendering. It must not claim this contract is satisfied
by modifying `A2aWiring`, by encoding a forward marker in `body`, or by
constructing a `UiMessage` directly.

## Fixture

The normative examples are
[`inbox-forward-v1.jsonl`](../../../android-compose/sharedLogic/src/commonTest/resources/contracts/inbox-forward/inbox-forward-v1.jsonl).
It is JSON Lines rather than `.json` because the existing `WireContractsTest`
intentionally treats every JSON file under `resources/contracts` as an
implemented Admin RPC and would reject this unregistered protocol. No
fixture-driven production projection test exists until the required producer
and live/history carriage exist.
