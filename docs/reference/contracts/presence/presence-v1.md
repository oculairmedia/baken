# Presence v1: which members a node is in contact with now (core-node, core-ffi)

Status: normative for `core-node` (`presence.rs`), `core-ffi` (`presence()`, `subscribe_presence`) and the Kotlin
roster in sharedLogic (`data/node/membership`). Builds on node-v1 (N-4, the `baken/log/1` session) and ffi-v1 (§3, §5).
Fixture: `presence-v1.json` beside this file, consumed by core-node's tests and by the Kotlin roster mapping test.

Presence is an observation this node makes of its own links. It adds no frame, no heartbeat and no gossip: it reads
the lifetime of the `baken/log/1` sessions the node already keeps (node-v1 N-4; core-log's ping keeps an idle session
alive, and a lost peer ends it).

## 1. What a node records

- PR-1 A peer is **online** while this node runs at least one `baken/log/1` session with it. A session counts from the
  moment its handler starts (the carrier authenticated the peer and the access hook admitted it as a member with
  `node.replicate`) to the moment the session ends, for any reason (the peer closed it, the link was lost, the
  membership check closed it, the node stopped). Two sessions with one peer (each side dialled the other) keep it
  online until both end.
- PR-2 **last_seen_ms** is the wall-clock time, in milliseconds since the Unix epoch, at which the peer's online state
  last changed: when its first session opened, and when its last session closed. While the peer is online it is the
  time it came online; once it is offline it is the time it went offline, which is the last time this node knew it
  was there.
- PR-3 A peer this node has had no session with since it started is absent from the presence view. Presence is
  in-memory: a restarted node starts with an empty view. Nothing is persisted and nothing crosses the network.
- PR-4 The view lists peers only; this node never lists itself.

## 2. Publication

- PR-5 The view changes only on an online/offline transition (PR-1); frames on a live session never change it. A
  subscriber is delivered the latest view, not every transition: transitions that happen before it reads the previous
  delivery are coalesced into one snapshot (watch semantics), so it may skip intermediate states (a peer that went
  offline and came back between two deliveries is simply online). Every delivery is a complete view; nothing may count
  deliveries to infer connects or disconnects.
- PR-6 The view is ordered by node id (lowercase hex), like the membership view.

## 3. FFI

| Rust | Kotlin | What |
|---|---|---|
| `presence() -> [PeerPresence]` | via `CoreNodeHandle.presenceViews()` | the view now; `NotRunning` when stopped |
| `subscribe_presence(listener) -> TaskHandle` | `presenceViews()`: `callbackFlow`, conflated | the current view at once, then the latest view after changes (PR-5) |

- PR-7a Lifetime, as for `membershipViews()`: the Kotlin flow lives until its collector is cancelled, and whoever stops
  the node cancels the collectors it started for it. The flow does not complete on its own when the node stops (the
  native task ends, but no completion signal crosses the boundary in v1); a shared completion signal for every core
  stream is separate work.
- PR-7 `PeerPresence` is `{node_id: hex, online: bool, last_seen_ms: u64?}`. `last_seen_ms` is always present in v1
  (PR-2 sets it at the first transition); it is optional so a later version can list a peer it has only heard of.

## 4. The roster (Kotlin)

- PR-8 The members view combines the membership stream and the presence stream of the same node (two subscriptions per
  view, whatever the roster's size; no per-member call and no client timer). Each roster member gets one
  `MemberPresence`:
  - this node itself: `Online`;
  - a peer listed online: `Online`;
  - a peer listed offline with `last_seen_ms`: `LastSeen(at)`;
  - anyone else (absent from the view, or offline with no time): `Unknown`.
- PR-9 Presence is shown only for active members. `Unknown` is never shown as offline: the row says
  `Not seen since this device started`, which is true both after a restart (PR-3) and for a member that cannot hold a
  log session (no `node.replicate`, for example the read-only preset).
- PR-10 The section renders presence in the member row's supporting text after the role: `Online`,
  `Last seen <age> ago` (`<age>` is `TimeLabels.age`; under a minute reads `Last seen just now`) or the PR-9 text for
  `Unknown`. The age is computed when the roster changes; an age shown for a peer that stays offline is not refreshed
  by a timer.

## 5. Not in v1

Presence of members without `node.replicate` (they keep only a catalog link), presence learned through another peer
(`ping.heard` gossip stays failover-only), and a last-seen time that survives a restart.
