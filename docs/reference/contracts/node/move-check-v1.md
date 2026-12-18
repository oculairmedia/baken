# Move check v1 and node control methods v1

The wire shapes are normative for the `:cli` command `node move-check` and for the host methods `node.placement.get`, `node.agent.adopt`, `node.agent.move`.

## 1. Node control methods
Each method has its own directory under docs/reference/contracts with `request-v1.json`, `response-v1.json` and `errors-v1.json`, like the router's existing methods. Only unscoped admin pairings may call these methods. Responses below are result objects. Error fixtures give the failure code and any structured fields. An ungoverned agent has a null placement and an open gate.

| Method | Params | Result |
|---|---|---|
| `node.placement.get` | `{agent_id}` | `{placement: {agent_id, holder_node_id: hex or null, epoch: {n, claimant}, state, retry_after_ms?}, gate, node_id}`; `placement: null` when this node has no log for the agent |
| `node.agent.adopt` | `{agent_id}` | `{node_id, epoch}`: `create_agent` with this node as holder. Refused `already_held` for an existing log except when completing an interrupted local genesis |
| `node.agent.move` | `{agent_id, target_node_id}` | `{epoch}` once the target opened its epoch. Errors: `move_aborted {reason, refusal?, detail: [string]}` (reason is placement-v1's abort name; detail carries a refusal's list), `not_holder`, `unknown_target`, `target_ineligible`, `busy` |
| `node.move.targets` | `{agent_id}` | `{epoch, heads, targets: [{node_id, name, online, check}]}`, served by the holder only; see [node.move.targets v1](../node.move.targets/targets-v1.md) |

- NC-1 All of them answer `core_off` when the node runs without the core.
- NC-2 `node.agent.move` is idempotent per `(agent_id, target_node_id)` while a move is running: a second call joins the first, whether the first came from this method or from the holder's own execution picker.
- NC-3 Ids cross as lowercase hex (nodes) and text (agents), as in ffi-v1.
- NC-4 (additive) When `reason` is `refused`, `move_aborted` also carries `refusal`: the target's P-31 code
  (`not_eligible`, `bad_epoch`, `store_format`, `runtime_parity`, `missing_profiles`, `h1_violations`,
  `path_conflicts`, `no_replica`), or `h1_violations` for a refusal in place of `verified` (P-33). It is absent for
  every other reason. A reader that does not know a code treats it as a refusal without a known cause.
- NC-5 (additive) Before anything starts, the holder's core refuses a request it cannot begin. `not_holder`: this
  node does not hold the agent. `busy`: this node is already moving the agent to another target (a request for the
  same target joins it, NC-2). `target_ineligible`: the target is an active member without `node.execute` and
  `store`. `unknown_target` stays the answer for a target that is not an active member or is this node.

## 2. The check
`node move-check --a <peer> --b <peer> [--stage 1|2]`. Environment: `BAKEN_MOVE_CHECK_A`, `BAKEN_MOVE_CHECK_B` (peer text, `baken-peer:v1:` form from ffi-v1), `BAKEN_MOVE_CHECK_TOKEN_A`, `_TOKEN_B` (pairing tokens), `BAKEN_MOVE_CHECK_MODEL_LOG_A`, `_B` (paths or URLs of each node's scripted-model request log), `BAKEN_MOVE_CHECK_OUT` (directory for the record).

- MC-1 Each step prints exactly one line: `MOVE_CHECK <n> <step> PASS|FAIL <json>`. The process exits 0 only if every step passed; the first FAIL ends the run after cleanup. It also writes `record.json` (every line's json, both node ids, wall times, bytes sent by each node from node.info counters).
  Before adopting the agent, the driver reads each core's endpoint counter through the protected
  `node.info` move-check request. It samples again after deleting the scratch agent. The
  `bytes_sent` object in `record.json` has keys `a` and `b`. Each sample identifies its core by
  `node_id` and contains `start`, `end` and `delta` as unsigned decimal strings. Both deltas must
  be positive. A missing sample, changed core or endpoint lifetime, or a non-increasing counter
  fails the check. If the final sample fails, the driver does not delete the scratch agent a second time. The endpoint totals include concurrent
  traffic and retransmissions during the trial. They do not measure the size of the moved agent.
- MC-2 Each node is dialled with a fresh endpoint per step that claims to test discovery; no step may succeed from another step's address cache.
- MC-3 Steps:
  1. `members`: both nodes report each other as active members with `node.execute` and `store`.
  2. `parity`: both report the same parity string with no `unknown` part.
  3. `adopt`: create a scratch agent on A (model `profile/check`, tag `baken:move-check`), `node.agent.adopt`.
  4. `turns_a`: one turn stating a fact (a random 12-character token), one turn that edits a memory block to hold a second token.
  5. `replica`: B's `node.placement.get` shows A as holder and B's log tip equals A's.
  6. `move_ab`: `node.agent.move` to B; record wall time.
  7. `store_b`: the manifest hashes on B equal A's checkpoint manifest.
  8. `turn_b`: one turn on B; B's model log shows a request whose prompt contains both tokens.
  9. `fenced_a`: a turn sent to A is refused `not_holder` naming B; A's model log has no new request.
  10. `epochs`: the two logs are equal and no epoch number repeats.
  11. `busy_move`: start a slow turn on B (the scripted model delays 5 s), call `node.agent.move` to A at once; either the answer is in A's transcript afterwards, or the call returned `move_aborted {reason: "quiesce_timeout"}` and B still holds.
  12. `move_ba` and `turn_a2`: as 6 to 9 with the roles swapped (skipped when step 11 already moved it; then only the turn and fence).
  13. `cleanup`: delete the scratch agent on the holder.
- MC-4 Stage 1 starts both nodes itself (two temp backend dirs, two App Servers on the pinned letta-code, the scripted model, Iroh bound to `0.0.0.0:0` with relays off) and adds each to one constellation with `sign_genesis_op` and `sign_add_member_op`. Stage 2 expects the nodes running and members already.
