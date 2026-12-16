# Node v1: the composition root (core-node)

Status: normative for `core-node`. Builds on node-protocol v1, log-v1, placement-v1, catalog-v1, membership-v1 and
projection-v1. The runtime model is core-architecture's: one tokio runtime per node, one actor per agent log, a
`RuntimeHost` implemented outside the core.

## 1. Runtime

- N-1 A node owns one multi-thread tokio runtime (2 workers on phones, 4 on desktop). There is no global runtime.
  Exported async calls run on it and can be awaited from any executor.
- N-2 Store calls are synchronous and run on the node's runtime (the SQLite store is fast enough for v1; a blocking
  pool is a later optimisation).

## 2. What a node holds

The node store, membership (the signed op log, the view evaluated from it, a claim judge over the current view), the
catalog node (samod), the carrier with the protocols below, the log hub (stored entries relayed to every session), the
feed journal index, and one actor per agent log it stores.

The membership op log lives in the node store's membership area. At start the node loads the stored ops (each
re-verified), then adds the ops the platform passes; every op that joins the DAG, including ops learned over
`baken/member/1`, is written in the same step. A stored op that no longer verifies, or belongs to another
constellation, fails start with the node's membership error (`NodeError::Membership`, a store error over FFI); a failed
write of a configured op fails start with the store error, since nothing else would resend it. After start, an op
whose write fails is left out as if never received and the insert returns the failure to its caller. For a push over
`baken/member/1` the node then answers after a retry delay rather than at once, so the peer resends at that pace and
two nodes never loop while a store is failing.

## 3. Protocols

| ALPN | Kind | Served by |
|---|---|---|
| `/letta/appserver/0` | node-protocol lanes | the node session (§4) |
| `baken/log/1` | byte stream | core-log's replicator driver, one session per link |
| `baken/place/1` | byte stream | one message per stream (§3.1) |
| `baken/member/1` | byte stream | one push per stream (§3.2) |
| `baken/blob/1` | byte stream | one payload fetch per stream (§3.3) |
| `meridian/automerge-repo/1` | byte stream | the catalog (catalog-v1) |

- N-3 One access hook: the catalog's gate for `meridian/automerge-repo/1`; for every other ALPN, members of the current
  view (and the in-process shell) are admitted and others closed `4403 peer_not_allowed` before any handler runs;
  `baken/member/1` admits every id the view has not tombstoned (a joining device pushes its proof there) and closes a
  tombstoned one `4403 peer_not_allowed` (membership-v1 §7).
- N-3a The desktop starts no core unless `baken.coreNode` or, when absent, `BAKEN_CORE_NODE`
  selects a mode. `identity` retains the Kotlin identity on loopback without discovery. `network`
  explicitly selects `0.0.0.0:0` with the carrier's default relays and lookup. Its seed is
  HMAC-SHA256 of the UTF-8 bytes of `baken core node key v1` under the host's Iroh seed. This
  key also signs membership operations. Each mode stores its own genesis and database by public
  node id. Switching modes never migrates or republishes a loopback membership.
- N-3b The headless Linux wrapper enables the loopback core with `--core-node` or
  `BAKEN_CORE_NODE=1` and requires `--own-app-server`. Its private `iroh-core.key` and per-id store live in
  `--core-node-dir` (default `~/.letta-mobile/wrapper-core`). The wrapper keeps its shell pairing key
  separate. The opted-in wrapper waits for the core before serving turns and refuses startup if
  the packaged library or backend lock is unavailable. External WebSocket hosts keep their own
  backend ownership. See [embedded node peering P-4](../embedded-node-peering/embedded-node-peering-v1.md)
  for pairing and placement ids.
- N-4 A node keeps a `baken/log/1` session with every peer it was told to connect to, redialling with exponential backoff
  (200 ms to 30 s). On a background phone a pending or new retry waits 30 s. Returning to the
  foreground wakes waiting peers immediately. The first explicit dial, established sessions,
  inbound traffic and other device classes keep their normal behavior. Every frame received marks the peer heard; every failed dial is recorded (failover liveness). When
  the peer closes the dial `4403 peer_not_allowed`, the node pushes its membership proof bundle to it over
  `baken/member/1` before the next redial (membership-v1 §7.4; nothing when it holds no proof or the proof exceeds the
  push budget).

### 3.1 `baken/place/1` exchanges

- N-5 The dialler writes one `u32 BE` length-prefixed BCBOR body (placement-v1 §wire) and closes; replies are exchanges of
  their own (C1 §5.10, one stream per exchange). A message naming a log (`move_request`, `prepare`, `claim_request`,
  `fenced`, and `commit` through its seal header) goes to that log's actor; a reply (`prepared`, `refused`, `verified`,
  `verify_failed`, `abort`) goes to the log of the move in progress with its sender.
- N-6 A `claim_request` goes to the log's actor, which answers as a voter (placement-v1 P-22): it decides V1-V3
  against its canonical line (complete seq = its canonical tip), the policy, and when it last heard the holder (itself
  counting as heard when it is the holder), persists the promise in the same transaction (V4), and sends `claim_vote`
  only after that commits; otherwise `claim_refused {promised | behind | holder_alive | not_voter}`. A `claim_vote`
  goes to the log its vote names.

### 3.2 `baken/member/1`

- N-7 Body `{0: 1, 1: [head bstr32…], 2: [op envelope bstr…]}`. From an active member, the receiver inserts the ops
  (each verified on insert); if the sender's heads miss any of its own heads, it pushes all its ops back. A node pushes
  all its ops when a log session reports `MembershipDiffers`. New ops re-evaluate the view, republish the catalog policy
  and re-evaluate every agent actor.

  From an id with no status or a rotated-away key, the push is bounded (membership-v1 §7.4): each envelope is charged
  against a fresh per-stream budget (64 ops, 64 KiB) before it is decoded, the ops read are evaluated on a copy of the
  log, and they are inserted (and stored) only when the pusher is then active, after which the push is answered as a
  member's. Otherwise the push is refused (`over_budget` or `missing_proof`) and nothing it carried is kept. The
  receiver handles every push before it closes its end of the stream, so the dialler's write returns after the push
  took effect or was refused.

### 3.3 `baken/blob/1`

- N-7a The exchange, its bounds and its verification are log-v1 §9.8 (R-55 to R-59). The node serves payloads it holds
  to members (N-3), at most `BLOB_SERVES` at once. A log session's stored entries with a missing payload, and at
  session start every missing payload the node holds, are fetched from that session's peer (then from the other peers
  the node knows for a stored entry), at most `BLOB_FETCHES` at once and one per payload hash; entries sharing that
  hash are attached from the local copy once it lands. A verified payload is attached in one transaction, and the
  log's actor re-evaluates (`LogChanged`). The fetch and the session-start scan run beside the log session: acks
  never wait for them (log-v1 §12).

## 4. The node session (subset)

- N-8 `auth` with a `request_id` from a member NodeId, or from the in-process shell, is accepted (`Pairing::NotReported`);
  anything else is refused `pairing_required`; a missing `request_id` is refused `request_id is required`.
- N-9 Before `auth`, every other frame is answered `error {message: unauthorized}`. After it, `admin_rpc` `node.info`
  returns `admin_rpc_response {success: true, result: <node.info>}`; another method fails with
  `Unknown admin method: <method>`; another frame type is `Unknown command type: <type>`. Turn commands stay with the
  App Server at the runtime host's endpoint.

## 5. The agent actor

One actor per agent log, the only writer of this node's entries for that agent. Commands are serialized. Turn input
does not pass through the actor: it reaches the runtime through the Kotlin node's turn path, which reads this node's
gate (N-14a) before it admits input (node-protocol-v1 N-4.6a).

- N-10 **Create** writes the genesis `epoch_open` (store format, runtime parity) and becomes holder.
- N-11 **Becoming holder** (genesis, move, failover, restart as holder): seed the exporter with the canonical line, start
  the backend watcher and the runtime (`RuntimeHost::start`), export anything newer, and write a checkpoint (E4: after
  every `epoch_open`).
- N-12 **Export.** A watcher burst or an explicit flush scans and appends one batch in one transaction, then publishes it to
  the hub. A checkpoint follows every 500 entries or 10 minutes after the first unchecked entry, at quiesce, and after
  every `epoch_open`. `feed_heads` are the highest feed seq per conversation on the line.
- N-13 **Feed journal.** The holder appends `feed_append` with `feed_seq = signed head + 1`, where the signed head is the
  highest feed seq recovered for that conversation from the canonical line (retained `feed_append` entries and
  checkpoint `feed_heads`), never the journal index alone. A missing journal row therefore never causes a sequence to be
  reused. If the journal head is ahead of the signed head, the append is refused. The append and its row are indexed in
  the same transaction. Before writer startup the holder rebuilds the journal from the signed line and removes rows that
  name a discarded branch of its own log. Replicas do the same reclassification and index every canonical `feed_append`
  when their log changes.
- N-14 **Move, source.** `check_request`, then placement's `MoveSource`: `prepare` to the target; on `prepared`, quiesce
  through the runtime host (then `RuntimeHost::checkpoint`, runtime-host-v1 RH-7), flush and write the checkpoint;
  after the idle fence, commit pending root and subagent memory edits before flushing. A failed
  memory snapshot aborts before the seal. Every checkpoint includes the exporter's findings.
  The tail reaches the target over the live `baken/log/1` session; on `verified`, write the seal and send `commit` (resent
  every 5 s until the target's `epoch_open` is canonical); then stop the runtime and the exporter.
  The source sets one monotonic deadline from the move options when the target is prepared. An inbound
  move request takes its initial timeout from policy. The host receives only the remaining budget on
  each call. An early busy result or an unconfirmed idle checkpoint is retried on the next actor tick.
  The original deadline still governs stop or abort.
- N-14a **Gate while moving.** `Node::gate` reads `moving` for the agent from the moment the source sets its gate to
  `moving` (on `prepared`, before it asks the runtime host to quiesce) until the move ends, and so does the ffi
  `placement()` (`gate` and `state` `moving`, `retry_after_ms` 2000). An abort reopens it (`active`);
  the seal makes the record `sealed_to(T)`, so the gate reads `not_holder`. The flag lives in memory only: after a
  restart the gate comes from the log alone (N-18a).
- N-15 **Move, target.** `check_prepare` with the target's facts: store format, runtime parity, missing model-profile
  bindings (every `profile/…` model in the agent and conversation records of the line must have a `ModelProfile`
  binding), the latest checkpoint's `h1_violations`, and the replica's tip. On a checkpoint at the tip of the source's
  epoch above the prepared position: recheck findings and live path ownership before sending
  verification. Report the bounded refusal details to the source. Install also checks all paths
  before replacing any file (placement-v1 A1-11). Materialize into `data/staging/<log id>` and verify; on `commit`, once the seal is
  stored with its payload, claim `epoch_open {reason: move}` over the seal, install staging into the backend, and become
  holder.
- N-16 **Fencing (F4).** A holder whose log shows a higher epoch (other than its own committed move) aborts the turn, stops
  the runtime and the exporter, and sends `fenced {log_id, epoch, head}` to the new holder.
- N-17 **Fenced report.** The holder assesses it (placement-v1 §7) and, for each divergence of that epoch not yet recorded,
  appends a `divergence` entry from projection-v1 §5.
- N-18 **Failover.** Each tick a replica that is not in a move runs placement's evaluator with its liveness view (last heard,
  last failed dial) and the configured node classes. On `claim` it claims `epoch_open {reason: failover}` over its canonical
  tip (`prior_head_seen` = that tip), materializes the whole line, installs it and becomes holder. With a quorum it
  first sends `claim_request {epoch: (max_n_seen + 1, self), parent: its tip, reason: failover}` to every voter (voting
  itself when it is one), tallies the votes for exactly that claim, and claims with the certificate once `required` are
  in; it asks again after `stagger_ms × 2^attempt` (8 attempts, then a full `after_ms` window), and drops the claim when
  the evaluator no longer says `claim` or the log moved past the request. Failover tolerates
  checkpoint findings but never replaces another agent's files. `Node::failover_findings` reads
  the last checkpoint before the current failover claim, even after the new holder checkpoints.
- N-18a **Restart** (C1 §5.5 crash table, from the log alone). A source whose segment is sealed (`ResendCommit`) never
  writes again: it sends `commit {seal}` every 5 s until the sealed-to epoch (or any higher one) is canonical. A holder
  of record (`ResumeAfterStartupCheck`) and a target whose seal has no open yet (`WriteOpen`) run the startup probe
  first (P-44): the probe passes when a store peer is heard after it started (no quorum) or `required` voters are
  (quorum, the node itself counting), or, when the window (`NodeConfig::startup_probe`, default 10 s) ends with no
  answer, only if `resume_alone`. Until it passes the node neither holds nor fails over. It then acts on the log as it
  is: resume holding, or write `epoch_open {reason: move}` over the seal, materialize the line, install it and become
  holder. Any other restart discards stale staging. A running node with no move in progress that sees a seal naming
  it, stored with its payload, opens the same way.
  For startup a log peer answers with a matching digest or a complete inventory. An open stream alone counts
  toward liveness only. While a relevant peer is exchanging its inventory, or its announced placement still
  needs signed entries, expiry of the window cannot authorize a stale writer. The local log decides placement.
  An empty peer can answer without sending entries. Revoked peers no longer count.

## 6. The runtime host and node.info

- N-19 `RuntimeHost`: `info()` (letta-code version, patch ids or their digest, boot-line counts, models), `start(agent,
  backend dir, hooks dir, env)`, `stop`, `quiesce(timeout) -> idle | busy`, `checkpoint`, `abort_turn`, `endpoint()`.
  Kotlin implements it on phones and the desktop; a Rust process supervisor may implement it on headless nodes. What
  each call means against App Server turns, who writes the agent log, the exact `env` and the composition are
  `runtime-host-v1.md` (amends this section).
- N-20 node.info is the N7 shape (`docs/reference/contracts/node.info/info-v1.md` on the N7 work): `schema 1`, `os`,
  `app_version` and `letta_code_version` reduced to a version token (`unknown` when absent), `store_format {major: 1,
  minor: 0}`, capabilities mapped from the node's membership capabilities (`ui`, `catalog`, `approve`, `node.execute` as
  `execute`, `store`) plus `always-on` for the always-on class, `models`, and `runtime_patches {source, applied, skipped,
  patch_ids_sha256}`.
- N-21 I6 parity is `letta-code@<version>+lcp:<sha256 hex of the sorted patch ids joined by "\n">`, with `unknown` for
  either part the host cannot see: no version or a blank one, or neither patch ids nor a digest.
  The loader digest stands for the ids (runtime-host-v1 N-21). An empty list digests the empty string.
  Parities match only under placement-v1 P-31a: equal and known, so a parity with an `unknown` part
  matches nothing, itself included. Move prepare (N-15) and failover (N-18) apply that rule; node.info's client
  compatibility rule (info-v1) also requires known runtime identity for execution.

## 7. The catalog placement copy

The log stays authoritative (catalog-v1 §0); the copy only lets any node list agents and their holders from the catalog.

- N-22 The constellation root: the node that issued C1's genesis op materializes the root document at the id genesis
  names (`catalog_root`), at start, when its store holds no copy: the genesis change of `baken.catalog.constellation/1`
  with `constellationId` the genesis op id, `createdAtMs` the genesis `ts_ms`, `meta.name` the genesis label, written
  under a fixed actor (the first 16 bytes of `blake3("baken.catalog.genesis " ‖ constellation id hex)`) so a re-run
  yields the same change. After a `catalog_root_move` the rollover writer owns the new root. Every other node registers
  the root id at start and finds it over sync.
- N-23 The writer: whenever a node becomes holder (genesis, move target, failover claim, restart resume) and may
  append (F4), it writes the `active` PlacementCopy of the current epoch's `epoch_open` (header and signature verbatim,
  `prevHolder` the claimant of `prior_epoch`) into the agent document, in one transaction that first reads the
  document and skips the write when a verified copy at or above that epoch is already there (catalog-v1 §6.1). A fenced
  or former holder writes nothing; the new holder's copy supersedes its own. Failed writes retry with backoff
  (200 ms to 5 s, 10 tries) and are then dropped; placement never waits on the catalog.
- N-24 The agent document: the holder writes the document the constellation directory lists for the agent
  (`agents[a].docUrl`). When none is listed it creates one and lists it (`kind: standard`, `name` the agent id until the
  shell sets it). Two creators racing are resolved by catalog-v1 §5 (`docUrl`: lowest id wins, the other is
  superseded); readers read both.
- N-25 The reader: `Node::catalog_placements` finds the root, registers every document it lists (catalog-v1 §2
  registry), and returns each listed agent with its PlacementView: the highest verified copy across the winning and
  superseded documents, with `effective` maxed with the node's own log as the high-water mark.

## 8. Not in v1 (open)

The holder's self-fence (P-43) and manual takeovers under a quorum, `handoff`/`released` placement copy states,
creating the shell document, `materialize_branch`, pushes on the session's push lane, and cleaning up an old
copy of an agent left in the backend after a takeover.
