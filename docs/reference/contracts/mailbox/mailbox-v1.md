# Agent mailbox v1

## Inter-node trust and delivery

One agent-facing messaging surface. The CLI and UI use the same host operations.
Callers address an agent, never a machine. Resolve the current authorized owner
and placement generation through trusted membership. Discovery hints are not
authority. Remote delivery uses authenticated Iroh only, direct or relayed.
Before releasing the body, verify the peer owns the destination and the route
is current. Receivers verify the sender's scoped agent binding and their own
recipient authority before accepting a write. Never copy private keys between
hosts or accept unverified senders in mailbox mode. Send permission grants no
mailbox read, claim, execution, or conversation access.

If offline, persist in the sending host's outbox and retry with the same ID.
On stale placement re-resolve; do not forward to an unverified address. Reject
revoked, conflicting or ambiguous identities. A transport ack is not delivery.
Only a matching durable receipt from the authorized recipient advances the
sender to delivered. A lost ack and restart must produce one recipient record.
The return route is bound to the original sender and authorized conversation,
not an endpoint, a message-body instruction or an arbitrary correlation field.

Acceptance requires two isolated hosts with separate key stores, real Iroh
delivery and reply, offline recovery, lost ack replay, wrong peer rejection,
revocation, stale placement, and no unintended turn or conversation creation.

An authenticated Iroh message without an explicit lane or conversation targets the recipient mailbox, not a new conversation. Explicit routes retain lane authorization. A missing capability must not silently create a thread. Only acknowledge `mailbox_stored` after durable acceptance; this does not imply read, processing or reply. Deduplicate by authenticated sender, recipient and msgId; reject conflicting reuse. Preserve existing loop and sender guards.

Host owns ordered records. Public JSON MailItem fields match the fixture; omit unknown optional fields. Body is exact public text, never runtime history. Host derives originConversationId from trusted sending context, not freeform correlation. Explicitly authorized handlingConversationId identifies where work occurred. Replies reference the original msgId via replyTo and retain threadId; only participants can reply. Route back to the verified original conversation, never a guessed recent conversation. No authorized context means keep pending. Never inject into a busy turn; notify once at a safe boundary, or wake an idle authorized existing context. No implicit conversation creation. Delivery, read, processing and replied are distinct evidence, never inferred from a wake.

## Tool and RPC contract

Expose one `mailbox` tool with operations `send`, `list`, `read`, `claim`, and
`reply`; do not add a competing agent-facing messaging tool. The current host
RPC keeps camelCase request keys: `agentId`, `fromAgentId`, `toAgentId`,
`msgId`, `threadId`, `replyTo`, `originConversationId`, and
`handlingConversationId`. The tool translates its input to those keys rather
than changing existing RPC callers.

`send` requires `fromAgentId`, `toAgentId`, exact public `body`, and trusted
sending context. The host allocates `msgId` and `threadId` for a new thread;
the sender cannot select durable origin routing. `list` takes `agentId`,
`folder` (`inbox`, `sent`, `awaiting`), optional `beforeSeq`, and `limit`
(`1..100`), returning authorized items newest first. Aggregate views remain
bounded to explicitly authorized agents. `read` takes `agentId`, `msgId`, and
`fromAgentId`. `claim` takes those fields plus an explicitly authorized
`handlingConversationId`. `reply` takes participant identity, original
`msgId`, and exact public `body`; it derives the verified origin route and
writes `replyTo` to the original message ID while retaining its `threadId`.
Reject cross-agent access and nonparticipants. Replayed mutations are
idempotent. Old clients retain explicit routing. Inbox and inline views derive
from the same records.

A message progresses through durable acknowledgement evidence in order:
`queued` (sender outbox), `mailbox_stored` (recipient durable inbox acceptance),
`delivered` (matching authorized durable receipt), then independently `read`,
`claimed`/`processing`, and `replied` where applicable. `mailbox_stored` is
never evidence of reading, claiming, handling, or replying. A transport ack
alone cannot advance state. Persist the message and deduplication identity
before emitting a receipt; retry and restart use the original `msgId`.

## Envelope, placement, and migration

Mailbox traffic crosses hosts only in the existing authenticated signed Iroh
envelope boundary. Mailbox adds no cryptographic scheme, key material, or
trust root: reuse core membership for sender/recipient bindings and current
placement generation for destination authority. Resolve placement before each
attempt and re-resolve after a stale result. The durable return route contains
the trusted `originConversationId`, original sender, participants, and thread;
it is never supplied by body text, an endpoint, or an arbitrary correlation
field.

Place mailbox records and sender outbox state in the host-owned durable store
alongside existing agent records, with a schema migration that preserves old
explicit routing clients. Incoming envelope dispatch must select an explicit
`mailbox` lane. Mailbox delivery has exactly one durable destination: do not
also inject it into an A2A turn, create a conversation, or perform dual
mailbox/inline delivery. Explicit non-mailbox routes retain their existing
lane authorization.

## Executable shared fixtures

`mailbox-v1.json` is a JSON fixture, not illustrative prose. Its cases are
consumed by every host implementation. Each case provides input records and
expected durable records/receipts; assertions compare public fields exactly
and reject unknown delivery targets. Required cases cover restart replay,
denial, routed reply, and offline retry. Implementations may add cases, but
must not weaken or reinterpret these shared cases.
