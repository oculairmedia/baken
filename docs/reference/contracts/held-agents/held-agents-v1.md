# Held agents v1: which agents each member holds, from the catalog (core-node, core-ffi)

Status: normative for `core-node` (`catalog_copy/held.rs`), `core-ffi` (`held_agents()`, `subscribe_held_agents`) and
the Kotlin members view in sharedLogic (`data/node/membership`). Builds on catalog-v1 (§3.2 the agent directory,
§3.4 the placement copy, §5 the placement rule) and node-v1 §7 (N-25, `catalog_placements`).
Fixture: `held-agents-v1.json` beside this file: `holdings` is read by core-node's `catalog_copy/held.rs` tests (HA-2 to
HA-4), `roster` and `move` by sharedLogic's `HeldAgentsRosterTest` (HA-11, HA-12).

A node reads who holds each agent from its own replica of the catalog: the constellation directory names the agents,
each agent document carries its holder's placement copy. Nothing here asks another node anything: no per-agent call,
no per-member call, and no client timer.

## 1. The view

- HA-1 The view lists every agent the constellation directory lists (catalog-v1 §3.2, deleted entries hidden), once
  each, ordered by agent id. An agent whose document has not reached this node is listed with no holder.
- HA-2 An agent's **holder** is the claimant of its effective epoch (catalog-v1 §5): the highest verified placement copy
  among its listed documents, maxed with this node's own copy of the agent's log; with no copy here, this node's log
  alone. `epoch_n` is that epoch's number. Both are absent when neither a verified copy nor a local log exists.
- HA-3 An unverified copy alone never names a holder (catalog-v1 §3.4: readers use the decoded epoch, never the plain
  fields).
- HA-4 An agent's **name** is the directory entry's name; a blank name reads as the agent id.
- HA-5 A node without a catalog root, or whose root has not arrived yet, has an empty view.

## 2. Publication

- HA-6 The view is recomputed when the membership view changes (a root move), when a peer comes or goes (presence-v1),
  and when the constellation document or any listed agent document changes here, by a local write or a merged peer
  change. A recomputation reads this node's replica only. The core keeps one change listener per listed document (not
  one per read), adds one when the directory lists a new document and drops it when the directory no longer does;
  bursts settle for 150 ms before the next read.
- HA-7 A subscriber is delivered the current view at once, then the latest view after it changes; an unchanged
  recomputation delivers nothing, and changes made before the subscriber reads the previous delivery are coalesced
  (watch semantics). Every delivery is a whole view.
- HA-8 While the constellation document or a listed agent document has not arrived here (HA-1, HA-5), the node also
  recomputes on a backoff from 1 s doubling to a 30 s ceiling, inside the core; the timer stops once every listed
  document is here. A node with no catalog root waits for the membership view to name one.

## 3. FFI

| Rust | Kotlin | What |
|---|---|---|
| `held_agents() -> [CatalogHolding]` | | the view now (a one-shot read, tests and diagnostics); `NotRunning` when stopped |
| `subscribe_held_agents(listener: HeldAgentsListener) -> TaskHandle` | `CoreNodeHandle.heldAgentViews()`: `callbackFlow`, conflated | the core's first read, then the latest view after changes (HA-7) |

- HA-9 `CatalogHolding` is `{agent_id, name, holder_node_id: hex?, epoch_n: u64?}`.
- HA-10 Lifetime, as for `presenceViews()` (presence-v1 PR-7a): the flow lives until its collector is cancelled.

## 4. The members view (Kotlin)

- HA-11 The roster combines the membership, presence and held-agents streams of one node (three subscriptions per view,
  whatever the roster's or the directory's size). Each member gets the agents whose holder is it, ordered by name and
  then id; an agent whose holder is no member, or that has no holder, is on no member's list.
- HA-12 A member's row shows how many agents it holds (`Holds 1 agent`, `Holds N agents`) and their names as chips;
  past three names it shows the first three and a `+N more` chip that shows the rest. Each name opens that agent where
  the host can open one (the shell's members view); elsewhere the names are plain. A member holding nothing shows no
  row.

## 5. Not in v1

Agents held by a node that left the constellation (listed on no member), the `handoff` and `released` copy states
(node-v1 §8), and showing an agent as moving while its move is in flight.
