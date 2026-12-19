# Replication v1: where an agent runs and whether this node's copy is current (core-node, core-ffi)

Status: normative for `core-node` (`replication.rs`, `Node::replication`), `core-ffi` (`subscribe_replication`) and
the Kotlin indicator in sharedLogic (`data/node/placement`). Builds on log-v1 (the `baken/log/1` inventory and `head`
frames), placement-v1 (P-63's placement object), presence-v1 and ffi-v1 (§3, §5). Fixture: `replication-v1.json`
beside this file, consumed by core-node's tests (`behind`) and by the Kotlin fold test (`fold`).

No other non-admin read says whether this node's copy of an agent is current: `node.placement.get` is admin-only and
the catalog's placement copy carries no tip. This stream is local to the node that runs it. Nothing new crosses the
network.

## 1. What a node records

- R-1 The status of one agent on this node is derived from this node's copy of the agent's log, as
  `placement(agent_id)` derives it: the holder and state of placement-v1 P-63 (`active`, `moving`, `placeless`,
  `superseded_unknown`), the canonical epoch's number and the canonical tip's seq. A node with no log for the agent
  has no status.
- R-2 **Announced heads.** A node records, per agent log, per peer and per segment epoch, the highest head seq that
  peer announced on its own `baken/log/1` session: every segment summary of its inventory (`have`) and every `head`
  frame. A head counts under the authenticated peer of the session that carried it, never under an id a frame names.
  Heads are in memory: a restarted node starts with none, and a peer's heads are not forgotten when its session ends
  (the last announcement is still the best estimate). This node's own id never counts.
- R-3 **Who may raise `behind`.** Only a peer that may legitimately hold a copy counts: an active member with
  `node.replicate`, judged against the membership view when the status is read (a revoked peer's earlier heads stop
  counting at once). A segment counts only when its claimant may hold a copy too and is not this node (a segment
  holds only its claimant's entries, so nobody is ahead of the holder in its own segment). An announced head is an
  observation, never authority: it changes no placement and wants nothing beyond what log-v1 already wants.
- R-4 **`behind`** is the highest counted head seq in any segment at or above this node's canonical epoch (epoch
  order: number, then claimant) minus the local canonical tip's seq, or zero when none is higher. A head in a newer
  epoch this node has not stored yet counts: the copy is behind a claim it has not seen.

## 2. Publication

- R-5 The status of one agent is re-read when its log stores entries from a peer, is re-evaluated, appends locally,
  hears a head for it (R-2), or changes its gate (a move's quiesce, an actor starting or stopping its epoch). Nothing
  else wakes it; there is no timer. Wake-ups between two reads coalesce, and a read equal to the last delivered
  status is not delivered again.
- R-6 `ReplicationStatus` is `{agent_id, holder: hex?, state, epoch: u64, local_tip_seq: u64, behind: u64}`. `holder` is
  P-63's `holder_node_id` (the claimant while active, the target while sealed to one, none when placeless or
  superseded). A delivery of none means this node keeps no log for the agent yet.
- R-7 **Lifetime.** A stream ends when its handle is cancelled (no further listener call) or when the node stops: the
  stop closes every replication stream before it waits for calls in flight, the stream delivers `on_closed` as its
  last call and the core drops the listener. A stream never keeps a stopped node alive. Subscribing to a stopped node
  fails `NotRunning`.

## 3. FFI

| Rust | Kotlin | What |
|---|---|---|
| `subscribe_replication(agent_id, listener) -> TaskHandle` | `replication(agent)`: `callbackFlow`, conflated, completes on `on_closed` | the status now, then the latest after changes (R-5) |

- R-8 `ReplicationListener` is `on_status(status?)` and `on_closed()`. A host opens one subscription per agent in view
  and cancels it when the agent leaves the view.

## 4. The indicator (Kotlin)

- R-9 The shell folds the status with presence-v1's view of the holder into one `ReplicationIndicator`:
  - no status: nothing is shown;
  - `state` `placeless` or `superseded_unknown`, or no holder: `NoHolder`;
  - `state` `moving`: `Moving`;
  - the holder is this node: `HeldHere`;
  - the holder is listed offline with a last-seen time: `HolderOffline(lastSeen)` (it outranks `behind`: the gap
    cannot close while the holder is away);
  - `behind > 0`: `Behind(n)`;
  - otherwise (including a holder this node has not seen since it started, presence-v1 PR-9): `CaughtUp`.
- R-10 The agent panel and the chat header show it as one quiet tonal chip naming where the agent runs (the holder's
  member name, else its short id) and the state. Tapping it opens the members view (`shell.members`) beside the page.
  A host without a core node (the browser) binds no source and shows nothing.

## 5. Not in v1

Currency of a host-served node seen from the browser, a per-conversation lag, and heads gossiped through a third
node's `ping.heard`.
