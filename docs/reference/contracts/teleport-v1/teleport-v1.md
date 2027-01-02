# Teleport v1: letta-code's `teleport_*` wire on Baken nodes, backed by the epoch-fenced move

Status: **Decisions 1–8 confirmed on 2026-12-15.** S1 (this contract's first
implementation) makes every node answer `teleport_probe`, `teleport_request` and `teleport_failed` truthfully. S2 adds a
same-host loopback teleport between two runtimes, S3 node to node over the core's move, S4 the target picker.

Fixtures: `fixtures/*.json` in this directory: one file per upstream discriminant, the Baken bundle manifest
(`bundle-manifest.json`, with the placement records before and after a teleport) and the Baken handoff and outcome
entries (`teleport-handoff.json`). Upstream declarations: `upstream/*.d.ts`, byte-identical copies from the pinned
package (section 1). Executable checks: `TeleportContractFixturesTest` (`:sharedLogic:jvmTest`, package
`ca.oculair.baken.data.teleport`) decodes every fixture frame through the Kotlin models, re-encodes it to an equal JSON
value, checks each frame's fields against the interface it claims in the vendored `.d.ts`, checks the recorded hashes
below, checks that the handoff entry carries exactly the bundle, continuation and reply of the other fixtures and that a
teleport changes only the teleported agent's placement, and runs the probe cases against the node's responder;
`scripts/appserver/verify-contract-baseline.mjs` (the `appserver-contract` job) fails when the vendored files differ
from the installed pinned package.

The spec sits in this directory because new Markdown under `docs/reference/contracts/` is only admitted as
`<dir>/<name>-vN.md`.

## 1. Upstream baseline (frozen)

Package `@letta-ai/letta-code@0.34.145`, integrity
`sha512-K/3yetSBoMEZiVRPEYr4Dv+U0RujYOj8lMY9PaLdv4/G7Uk4qPqvZvX0KWthSgqERpd4rmXWlT3KGYWdpLu63g==` (the repository's one
letta-code pin, `lettaCodeIntegrity` in `android-compose/letta-code-runtime/letta-code-runtime.properties`), Apache-2.0,
copyright Letta. `input-command.d.ts` changed with 0.34.145 by additions only (batched input, sync command, recovery
owner); the other three are byte-identical to the 0.34.98 copies. The four files are unmodified copies of
`dist/types/types/<name>`:

| Vendored file | sha256 |
| --- | --- |
| `upstream/teleport-protocol.d.ts` | `b5a6f39544aa05059e353fa8112ff0bdc213f0f0ad8f99a0ecdef7f412b07be1` |
| `upstream/runtime-scope.d.ts` | `9e9604a8d888cd8f95bb0aa8fe60c44a1a28db92951024891630f5a37e576ec4` |
| `upstream/client-preferences.d.ts` | `39a1cb4bacd5c19b2f8869843df3bb5649803d640b1b80edd4642e438f8edd67` |
| `upstream/input-command.d.ts` | `b5d010083a33c08db2f00f2cbf0d261b44973547b20a53a3ed86fa28a2e8743e` |

`ApprovalCreate["approvals"]` (from `@letta-ai/letta-client`) stays raw JSON everywhere in Baken: a continuation's
approvals are relayed, never interpreted or rewritten. The continuation as a whole is relayed the same way.

What the declarations do not say, observed in the `letta.js` of 0.34.98 and not re-read for 0.34.145 (modules `websocket/listener/teleport.ts`,
`teleport-continue-input.ts`, `teleport-failed-ack.ts`, `cli/subcommands/teleport.ts`, `backend/backend-mode.ts`):

- **U-1 Probe.** `supported` is `resolveBackendMode() === "api"`; the three guarantee flags are always `true`. So
  `supported: false` already appears on the wire although the declaration types it as the literal `true`. Baken nodes
  run letta-code with `LETTA_LOCAL_BACKEND_EXPERIMENTAL`, so their runtime's own answer is `false`. Only the probe
  reads the backend mode: the source's drain and claim (U-4), the target's continuation (U-5) and failure (U-6) run the
  same on the local backend, which is what R-2 builds on.
- **U-2 Orchestration is not in the runtime.** `letta teleport <computer>` calls Letta Cloud
  (`POST /v1/environments/runtimes/{agent}/{conversation}/teleport {targetConnectionId, idempotencyKey}`); the cloud
  drives the two runtimes with the frames below. A runtime only ever plays source or target.
- **U-3 Target pre-arm.** `runtime_start.teleport_id` makes the target runtime expect that teleport's
  `teleport_continue` for 60 s; another teleport id is refused with "Teleport continuation does not match the expected
  handoff".
- **U-4 Source.** On `teleport_request` an idle runtime answers `teleport_ready` at once. A busy one drains the inputs it
  already accepted and claims the teleport at the next turn boundary; `continuation.approvals` are the tool results and
  decisions the source already produced for the interrupted turn. A second teleport of the same conversation is answered
  `teleport_ready {success: false, error: "Conversation already has a teleport pending"}`. The same `teleport_id` again
  re-sends the same `teleport_ready` (the key is agent, conversation, teleport id). Since 0.34.98, when the accepted-input
  ledger exists, the runtime sends `teleport_ready` only after the pending turn commit (`teleportReadyDeliveryGate`), so
  it can arrive later than the turn boundary.
- **U-5 Target.** `input {payload: teleport_continue}` is admitted once per `teleport_id` (the input-disposition ledger;
  a replay is acknowledged as a duplicate) and runs one turn: an approval message carrying `continuation.approvals`
  (otid = teleport id) and the user message `Teleportation to this environment is complete...` (otid
  `<teleport id>:continue`). It is refused while the runtime is processing, and without an agent id.
- **U-6 Failure.** `teleport_failed` to the source is acknowledged with `teleport_failed_ack {accepted: true}` (only when
  it carries a `request_id`), and the source continues the task itself with a `Teleportation failed` reminder and the
  same approvals. A `teleport_failed` for a teleport the source does not know is answered with nothing; a duplicate is
  acknowledged again.
- **U-7 Source retention.** After it sends a successful `teleport_ready`, the source runtime keeps that teleport pending
  for 5 minutes (`retainTeleportForRecovery`, `TELEPORT_RECOVERY_TTL_MS`), so a resent request gets the same answer.
  While it is pending the runtime refuses every ordinary input to the conversation ("Conversation is switching
  computers") and drops its task notifications. A `teleport_continue` of the same teleport does not clear it:
  `clearPriorReadyTeleports` skips the current teleport id and clears only other teleports' ready entries. So one
  runtime cannot be both the source and the target of one teleport: after the continuation turn the conversation would
  refuse input for 5 minutes.

## 2. Wire rules (borrowed wire)

- **W-1** Every `teleport_*` frame and the `teleport_continue` payload keep the upstream names and shapes verbatim. Baken
  adds no field to them and defines no parallel `move_*` protocol on this surface.
- **W-2** Readers tolerate unknown fields in every frame.
- **W-3** Capabilities narrow, never widen. A node sends `false` for each guarantee it does not give for the probed
  conversation right now, including the three flags upstream types as `true` (deviation D-1).
- **W-4** `teleport_ready.client_preferences` is required: a node sends the preferences it stores for the conversation,
  or `{}`. `mode` is sent only when the node knows the conversation's permission mode.
- **W-5** One teleport is keyed by (agent id, conversation id, teleport id), as upstream (U-4). Replaying a key returns
  the first outcome and never starts a second move: a replay while the teleport runs attaches to it and gets its outcome
  when it settles, and a replay after it settled gets the recorded outcome, from the outcome ledger of section 5.1
  (L-1 to L-4).

## 3. Roles on a Baken node

- **R-1** The node that holds the agent (its core placement gate for the agent is `active`) is both the **source** and
  the **orchestrator**: a client (the shell, the CLI, a future Letta registry) sends `teleport_probe`, `teleport_request`
  and `teleport_failed` to that node on the node protocol's control channel. There is no cloud in the path (D-2).
- **R-2** Toward its own letta-code runtime the source node speaks the upstream frames unchanged: `teleport_request` to
  drain and release the conversation (U-4), `teleport_failed` to resume it (U-6). The target node pre-arms its runtime
  with `runtime_start {teleport_id}` (U-3) and continues with `input {teleport_continue}` (U-5). The source's runtime is
  never the target's runtime, including in a loopback (A-5, U-7).
- **R-3** Host authority. The host owns turns and the timeline: clients hold no teleport lock, run no watchdog and poll
  nothing. A client observes `teleport_ready` and, on success, reattaches to the target node's feed.
- **R-4** A client never sends `teleport_continue`. A node accepts that payload only from itself, for a teleport it
  pre-armed as the target; a client's `input {payload: teleport_continue}` is answered `input_accepted {accepted:
  false}` and never reaches the runtime.

## 4. Granularity: the teleport bundle (decision of 2026-12-04)

Upstream teleports a conversation's runtime between environments that share one server-side store. Baken nodes each hold
their own store, so what must be present and verified on the target is defined here.

- **B-1 Carried.** (1) The conversation being teleported: its messages, its pending approvals and the in-flight
  continuation. (2) The agent's memory tree (memfs `system/` and `reference/`) at a verified HEAD. (3) Related memory:
  the subagents this conversation dispatched and, recursively, theirs (session-tree children, kind `subagent`), with
  their conversations and memory trees, as verified replicas (B-7); other agents only where this conversation links
  them.
- **B-2 Not in the bundle.** The agent's other conversations. They are in the agent's log, which the target already
  replicates (placement v1 P-31 refuses `no_replica` otherwise): the move's top-up sends only the tail the target lacks,
  and P-33 verifies them with the rest of the agent's checkpoint (B-6). Teleport adds no transfer of its own for them,
  and they stay readable from the source's replica. Workspace files, processes, credentials and installed tools never
  move.
- **B-3 Related closure.** Breadth-first from the teleported conversation over session-tree child edges, depth at most
  3. A deeper descendant is left out. The manifest records `truncated: true` and the picker shows the truncation. Linked agents (explicit links from the
  conversation) are added at depth 1 and not expanded.
- **B-4 Bundle manifest.** Written by the source into its handoff entry (H-1) at the quiesce point and verified by the
  target before the commit point, in addition to placement v1's own verify (B-6); the target compares every listed hash
  exactly. Shape (`fixtures/bundle-manifest.json`):

  | Field | Meaning |
  | --- | --- |
  | `teleport_id`, `agent_id`, `conversation_id` | the teleport key (W-5) |
  | `memfs.head`, `memfs.files[] {path, sha256}` | the agent's memory tree at the verified HEAD |
  | `conversations[] {agent_id, conversation_id, parent_conversation_id, depth, message_count, last_message_id, sha256}` | the teleported conversation (depth 0) and the closure (B-3) |
  | `related_agents[] {agent_id, relation, log_seq, memfs}` | `relation` is `subagent` or `linked`; `log_seq` is the related agent's canonical tip `seq` the source read its hashes at |
  | `closure {max_depth, truncated}` | B-3's bound and whether it cut anything |
  | `pending_approval_tool_call_ids[]` | approvals still waiting for a person: they stay pending on the target |

  Hash basis: the hashes a checkpoint already uses (log v1 section 1.2), computed from the same bytes on every node.
  `memfs.head` is the memory repo's HEAD as a checkpoint's `refs` list it (git's object id). `memfs.files[].sha256` is
  SHA-256 of the blob's content bytes at that HEAD, without git's object header and without line-ending conversion;
  `path` is relative to the repo root. `conversations[].sha256` is SHA-256 of the conversation's
  `conversations/<key>/messages.jsonl` bytes (log v1 R-21), the value a checkpoint manifest of the owning agent lists
  for that path: for the teleported agent at the move's checkpoint, for a related agent at its `log_seq`.
  `message_count` and `last_message_id` are informative and never compared.
- **B-5 Running subagents.** A subagent of the closure that is still running is part of the drain (P-32): it finishes
  where it runs, before the checkpoint and within the quiesce timeout, and the manifest records its conversation as that
  run left it. If it is still running at the deadline, abort the move before the checkpoint. A teleport never
  silently stops, abandons or restarts the subagent.
- **B-6 One writer per agent.** Placement is per agent, so teleporting conversation C moves the agent's writer for every
  conversation it has. Before confirmation, show that all conversations of the agent will run on the target.
  The move increments the agent's epoch. Placement v1's verify therefore runs unchanged. P-33
  compares the agent's whole checkpoint manifest and refs, which is what P5 and I-5 rest on. The bundle manifest is
  verified in addition: it adds what the agent's checkpoint does not cover, the related agents' parts (B-7), and repeats
  C and the memory tree, which the checkpoint covers too. After the commit, new turns of every conversation of the agent
  run on the target.
- **B-7 Related agents keep their placement.** A teleport moves one writer, the teleported agent's. A related agent
  (subagent or linked) keeps its own holder and epoch: the bundle makes the target hold a verified replica of its parts
  (its conversations of the closure and its memory tree, at `log_seq`), so the teleported conversation reads them on the
  target, and nothing of its placement changes. A new turn of a related agent runs on that agent's holder, as for any
  agent the constellation holds elsewhere; moving it is a teleport or move of its own. `teleport_ready` reports only the
  teleported agent. Why not move them too: N agents would need N epoch-fenced moves with no atomic commit across them,
  so ordering, partial failure and what the client sees would all need defining, for agents whose runs are over (B-5).
  The `placement` records of `fixtures/bundle-manifest.json` show a committed teleport: the teleported agent's holder
  becomes the target at epoch n + 1, and every related agent's record is unchanged.

## 5. Mapping onto the epoch-fenced move (placement v1, section 5)

| Teleport step | Source node does | Placement v1 | On failure |
| --- | --- | --- | --- |
| `teleport_probe` | evaluates section 7 for the probed scope and answers `teleport_probe_response`; no side effect | P-3 (may append), P-30 preconditions | n/a |
| `teleport_request {target}` | checks authorization (T-4), then looks up the key (L-2). A known key gets its original outcome. For a fresh key check scope support and sibling activity (T-7) before resolving `target.device_id` to a member (section 6), or takes the loopback path when it is the node's own id (A-5) | P-30 `move_request` | refusal: `teleport_ready {success: false, error}`; nothing is recorded (L-1) |
| | asks the target to prepare | P-31 `prepare` / `prepared` | each P-31 refusal reason becomes the `error` text; epoch unchanged, nothing recorded |
| | sets the agent's gate `moving`: new inputs for every conversation of the agent are refused (P-3), and every active turn of the agent drains. C's turn drains through its runtime: the node sends it `teleport_request`, the runtime claims at a turn boundary (U-4), and its `teleport_ready.continuation` is kept. A sibling turn admitted between T-7 and gate closure drains under P-32. A running subagent of the closure finishes (B-5). Then the node appends the handoff entry H-1 (section 5.1) and, right after it, the checkpoint | P-32 quiesce, checkpoint | quiesce timeout: `teleport_failed` to its runtime (U-6), gate reopened, outcome entry H-2, `teleport_ready {success: false}` to the client |
| | streams the tail; the target, complete up to the checkpoint, materializes the agent into staging and verifies its whole checkpoint manifest and refs, unchanged, and in addition the bundle manifest it reads from H-1, fetching the related agents' logs it lacks up to their `log_seq` | P-33 top-up, verify | `verify_failed` (a mismatch in either manifest, or a related part it cannot fetch): as above; the source keeps placement, no epoch bump |
| | appends the seal | P-34 commit point | after the seal nothing aborts |
| | the target opens the epoch, reads H-1 from its replica of the log, sends its runtime `runtime_start {teleport_id}` and then an `input` whose payload is H-1's `continue`, byte for byte (`teleport_continue {source, continuation}`) | P-35 open | the target retries from H-1 (P-35 is idempotent, U-5 admits once) |
| reply | H-1's `ready` (`teleport_ready {success: true, active_turn, mode, continuation, client_preferences}`) to the client, only after the target's open | | |
| `teleport_failed` from a client | before the seal: abort as a failed verify (H-2), then `teleport_failed_ack`; after the seal or for an unknown teleport: no answer (U-6); a key settled by H-2: acknowledged again (U-6) | P-34 abort | |

### 5.1 The handoff entry and the outcome ledger

The continuation, the bundle manifest and each teleport's outcome travel in the agent's own replicated log, never on the
node control channel (R-4): the target reads them from its replica, a retry reads the same bytes, and every replica can
answer a replay. Both entries use the ignorable kind range (log v1 R-22), so a node without teleport stores, relays and
materializes around them, and neither is compactable, so log v1's pruning keeps them. Fixture
`fixtures/teleport-handoff.json`.

- **H-1 `teleport_handoff`**, log payload kind `0x8100`, written by the source immediately before the P-32 checkpoint, so
  the target holds it once it is complete up to the checkpoint. BCBOR map `{0: teleport_id tstr, 1: conversation_id
  tstr, 2: target device_id tstr, 3: bundle tstr, 4: continue tstr, 5: ready tstr}`. Keys 3 to 5 are UTF-8 JSON text,
  carried verbatim as `feed_append` carries a feed entry: `bundle` is the manifest (B-4); `continue` is the
  `teleport_continue` payload the target sends, whose `source` is the source node (A-4), whose `continuation` is the
  source runtime's, unchanged (approvals, `terminal_consumer_ids`, I-4), and whose `client_preferences` are the
  conversation's; `ready` is the `teleport_ready {success: true}` the node replies with, carrying the same continuation
  and preferences. Host-neutral (H1): node ids, conversation ids and upstream JSON, and no path or binding of the source.
- **H-2 `teleport_aborted`**, kind `0x8101`, `{0: teleport_id tstr, 1: conversation_id tstr, 2: ready tstr}`: the
  `teleport_ready {success: false, error}` of a teleport that aborted at or after P-32 (quiesce timeout,
  `verify_failed`, `fenced`, a client's `teleport_failed`). The source appends it as its first write once its gate is
  `active` again, and, after a restart, for an H-1 with neither a seal naming its checkpoint nor an H-2 after it (the
  crash table's "source before the seal": no move happened). The abort itself still writes nothing but H-1 and its
  checkpoint (P5).
- **L-1 The ledger is the agent's log.** A key is settled by an outcome entry: success is an H-1 whose checkpoint a seal
  names (in a loopback, an H-1 alone, A-5); failure is an H-2. A request refused before P-32 (P-30, P-31, section 7)
  records nothing: no move started, so a replay is evaluated afresh and still starts at most one.
- **L-2 Lookup before anything else**, for `teleport_request` and `teleport_failed`: (1) a teleport of this key running
  on this node: attach to it and answer with its outcome when it settles (D-4: up to the quiesce, top-up and verify
  timeouts); (2) a key settled in this node's replica of the agent's log: answer its recorded `ready` (for
  `teleport_failed`, what the mapping's last row says); (3) otherwise the key is unknown and section 7 applies.
- **L-3 Retention.** Outcome entries live as long as the agent's log, so a replay at any later time, to the source, the
  target or any other replica, gets the first outcome. Upstream keeps an outcome for 5 minutes (U-7); keeping it longer
  narrows nothing a node claims (D-5).
- **L-4 One run per key.** While a key runs, the source's executor is the only writer of its outcome; a concurrent
  duplicate attaches to the same run and never starts a second one.

**Loopback (S2).** A request whose `target.device_id` is the holder's own node id (A-5) runs on one host with no prepare,
top-up, checkpoint, seal or epoch bump, because the holder does not change. The source runtime drains and claims as in
P-32; a second runtime process on the same host, pre-armed with `runtime_start {teleport_id}`, takes the continuation;
once it admitted it (U-5) the node appends H-1, which settles the key, or H-2 when the continuation is refused. Two
runtime processes are required: with one runtime as both source and target, the conversation would refuse input for 5
minutes after the continuation turn (U-7). The loopback proves the drain, the continuation, the outcome ledger, the
replay and the failure path on one host.

## 6. Target addressing

- **A-1** `target.device_id` is the target node's identity: its Iroh node id as the membership view prints it (hex).
  It is route-independent and the only field a node resolves.
- **A-2** `target.connection_id` is an opaque route hint. A node never addresses by it; it is kept so a future Letta
  registry can enrol a Baken node with its own connection ids without a translation layer.
- **A-3** `target.connection_name` and `source.connection_name` are display names (the member's name).
- **A-4** `source.device_id` in `teleport_continue` is the source node's id. The list a client picks from (upstream's
  `letta teleport list`) is the membership's active members with `node.execute` and `store`, other than the holder.
- **A-5 Loopback.** `target.device_id` equal to the holder's own node id asks for the loopback of section 5, the one
  request P-30's "the target is another node" rule does not refuse. A node runs it only when it has a second runtime
  process for the conversation. Otherwise it answers with the T-1 refusal. Since the probe has no target field,
  the target list must mark only the local route as supported when only a loopback executor is available.

## 7. The probe's truth table (S1)

A node answers for the scope it is asked about, from what is installed and true now:

| Condition, in order | `supported` | `drains_accepted_inputs` | `idempotent_continuation` | `transfers_terminal_consumers` |
| --- | --- | --- | --- | --- |
| No teleport executor is installed on this node (every node at S1) | `false` | `false` | `false` | `false` |
| An executor is installed but cannot teleport this scope (for example this node is not the agent's holder) | `false` | `false` | `false` | `false` |
| The executor holds this scope but another conversation of this agent is busy (T-7) | `false` | `false` | `false` | `false` |
| The executor can teleport this scope | `true` | what it guarantees | what it guarantees | what it guarantees |

- **T-1** If the key is unknown (L-2) and no installed executor can serve this scope, answer
  `teleport_ready {success: false, active_turn: false,
  client_preferences: {}, error}` with `error` = `Teleport is not supported on this node` (fixture case
  `baken-refused-unsupported`). A known key is answered from the ledger first, even when the node can no longer teleport
  the scope: after a committed move the source is no longer the holder, and during one its gate is `moving`.
- **T-2** A `teleport_failed` whose key the node does not know is answered with nothing (U-6); with no executor every key
  is unknown.
- **T-3** Not advertised: no node advertises a `teleport` capability (auth response, `node.info`) until it can answer
  `supported: true` for some scope.
- **T-4 Authorization.** `teleport_probe` needs `chat.read`. `teleport_request` and `teleport_failed` need `admin.full`:
  a teleport moves the agent's writer for every conversation it has (B-6), so a per-conversation grant such as
  `conversation.manage`, which the chat role a scanned phone invite gets holds, must not gate it. A dedicated
  agent-level capability would require separate review. All three frames name an agent and a conversation under `runtime`, so the
  peer's agent scope and the conversation-owner check apply first, before any side effect, as for `runtime_start`.
- **T-5** A frame whose `runtime` names no agent (`agent_id` absent or `null`: an agent-free conversation) does not fit
  upstream's `RuntimeScope<string>`, and there is no placement to move: it is answered as a malformed frame (T-6) and
  reaches no executor.
- **T-6** A teleport frame that does not fit its declaration is answered `{type: "error", request_id, message:
  "invalid <type>"}`, with the frame's `request_id` whenever one can be read, so the client can match the answer to its
  request. The answer never quotes the frame.

- **T-7 Busy sibling.** For an authorized, otherwise supported scope, check for an in-flight turn in any other
  conversation of the same agent. The probe clears all four flags and carries no reason field. For a fresh key,
  immediately return `teleport_ready` with `success: false`, `active_turn: false`, `client_preferences: {}` and
  `error: "Another conversation of this agent has a turn in progress"`. Do not reveal the other conversation's
  identity or content. Do not prepare a target, change the gate or record an outcome. The same key can be tried
  again after the other turn finishes. Replays still follow L-2 first. Work on the requested conversation drains
  normally. This preflight does not replace the admission fence, quiesce or timeout in P-32.

## 8. Level 1, act remotely (decision of 2026-12-04): shares identity, not this wire

Two levels exist. Level 2 is this contract: teleport moves the agent's home. Level 1 keeps the home where it is and runs
tools, files and processes on a target node the agent names (when the target is a client node, the agent acts there
through that node's own capabilities). Level 1 needs no placement or epoch machinery and does not use `teleport_*`.
Both levels share: the target identity of section 6; capabilities advertised by the target (`node.execute`, `store`,
and a client-act grant), negotiated rather than inferred from versions; permissions that only narrow across nodes;
idempotency keys namespaced by the calling node.

The remote action contract requires its own review before implementation.

## 9. Invariants

- **I-1** Workspace files, processes, credentials and installed tools never move.
- **I-2** Accepted inputs are drained, not dropped: an input accepted before the quiesce point, for any conversation of
  the agent, runs exactly once, on the source before the checkpoint or on the target after the open. While the gate is
  `moving` new inputs are refused, never queued on the source.
- **I-3** Continuation is idempotent by teleport key (W-5): every P-35 retry sends H-1's `continue` byte for byte, and
  the target runtime admits it once (U-5).
- **I-4** Approvals move as `continuation.approvals` exactly as the source produced them; a move never approves anything.
  Approvals still waiting for a person stay pending on the target, in C (B-4) and in every other conversation of the
  agent: they are in the agent's log and surface again on the target (`runtime_start {recover_approvals}`).
- **I-5** Before the seal every failure leaves the source holding at the same epoch, having written for the move nothing
  but H-1 and its checkpoint (placement v1 P5), then its H-2; after the seal the target's open is the only outcome.
- **I-6** Divergence is recorded, never discarded: a late open or a racing failover is a divergent tail of the agent's
  log, shown as a fork.

## 10. Named tests and the stage that owns each

| Test | Stage |
| --- | --- |
| Every fixture frame round-trips through the Kotlin models and matches its interface in the vendored `.d.ts`; the vendored files match the recorded hashes and the pinned package | S0/S1 |
| Every upstream discriminant has a fixture and a row in section 5 | S0/S1 |
| The handoff entry carries the bundle manifest, the source runtime's continuation and the reply unchanged; a committed teleport changes only the teleported agent's placement record | S0/S1 |
| A node with no executor answers the probe with every flag `false`, refuses a request with T-1's frame, answers `teleport_failed` with nothing; capability, agent-scope and conversation-owner gates deny first; `teleport_request` and `teleport_failed` need `admin.full` | S1 |
| Replay at the responder: a key the executor knows is answered with its outcome before T-1, even when the executor can no longer teleport the scope | S1 |
| Loopback between two runtime processes on one host: drain, continuation from H-1, replay, failure path | S2 |
| Drain: an input accepted during the quiesce is delivered on the target exactly once | S2 |
| Idempotency: a duplicate `teleport_request` with the same teleport id yields one move; a replay during the move attaches and one after it gets the recorded outcome | S2/S3 |
| Approval carry-over: a pending approval survives and is not auto-approved | S2 |
| Refuse a fresh key while a sibling runs, preserve replay and allow a retry after the sibling finishes | S1 |
| Quiesce: a sibling admitted in the race before gate closure ends before the checkpoint; inputs during `moving` are refused; a pending approval in another conversation surfaces on the target | S3 |
| Handoff: the target continues from the H-1 in its replica, and a P-35 retry sends the same bytes and is admitted once | S3 |
| Verify mismatch: a mismatch in the checkpoint manifest or the bundle manifest ends in `teleport_ready {success: false}`, the source keeps placement, no epoch bump, and H-2 records it | S3 |
| Bundle: teleporting C carries C, the memfs tree at HEAD and C's subagent children; the agent's other conversations are absent from the bundle and still readable from the source | S3 |
| Related agents keep their placement: after a committed teleport only the teleported agent's record changed (holder = target, epoch n + 1); each related agent keeps its holder and epoch, and the target reads its parts from a verified replica | S3 |

## 11. Deviations from upstream

| # | Upstream | Baken | Why |
| --- | --- | --- | --- |
| D-1 | the three guarantee flags are always `true` | each is `false` unless guaranteed for the scope | W-3: a probe that claims what the node cannot do would start a teleport that cannot finish |
| D-2 | Letta Cloud orchestrates | the source node orchestrates | there is no cloud registry for self-hosted nodes (`letta teleport list` answers `Unauthorized` without a Cloud agent) |
| D-3 | runtimes share one store, nothing is verified | the agent's whole checkpoint (placement v1 P-33) and the bundle (B-4) are verified before the commit point | each node holds its own store |
| D-4 | `teleport_ready` comes from the source runtime when it releases | the node replies only after the target's open | the client must not reattach to a target that has not taken over |
| D-5 | the runtime keeps an outcome for 5 minutes (U-7) | the agent's log keeps it as long as the log (L-3) | a client that reconnects after a 10-minute top-up must still learn the outcome |

## 12. Confirmed decisions

1. The picker discloses the agent-wide transfer before the user commits it. The whole checkpoint remains required.
2. Running subagents finish before the checkpoint. A timeout fails the move.
3. Traverse at most three child levels, disclose truncation and never follow a linked agent recursively.
4. Keep `chat.read` for probes and `admin.full` for requests and failure reports, with the scope checks in T-4.
5. Review remote actions separately before implementation.
6. Related writers stay in place. Verify their referenced replicas before the seal.
7. Refuse a fresh teleport immediately while a different conversation of this agent is busy (T-7).
8. Retain outcomes for the lifetime of the agent's log, including across redials and restarts.
