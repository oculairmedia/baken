# node.move.targets v1

List the members the serving holder could move one agent to now, with the holder's own view of each. This is the
execution picker's source for Move now (placement-v1 §5, the epoch-fenced move). It is not a teleport probe and
asks no member anything: [node.teleport.targets](../node.teleport.targets/targets-v1.md) keeps the teleport question.

| Method | Request | Result |
| --- | --- | --- |
| `node.move.targets` | `{agent_id}` | `{epoch: {n, claimant}, heads: [hex], targets: [{node_id, name, online, check}]}` |

`agent_id` is a required nonblank string. The method accepts no route, address, target, conversation, membership
list or extra field. Only an authenticated, paired device with unrestricted `admin.full` may use this method. Both
the control channel and the RPC stream check the capability before dispatch. The handler verifies that the same
endpoint still has unrestricted access.

- MT-1 Only the holder answers. The serving node must hold the agent: an active placement whose holder and epoch
  claimant are this node and whose gate is `active`. Any other node answers `not_holder`.
- MT-2 Read the holder's running core only: its placement, its verified membership view and its presence view
  (presence-v1). No endpoint is dialled, no frame is sent to a member and nothing is cached between calls.
- MT-3 `targets` lists the active members with both `node.execute` and `store`, excluding the holder, in ascending
  lowercase hexadecimal `node_id` order. An invite, an attempted or aborted join, and a retired or revoked key grant
  no eligibility. `name` is display-only and may be null.
- MT-4 `online` is the holder's presence for that member (presence-v1 PR-1): true while the holder runs a session
  with it. A viewer's own presence says nothing about the holder's link and is never substituted.
- MT-5 `check` is the target's answer to the read-only move check (placement-v1 A2): `{reason, detail}` where `reason`
  is a P-31 code or null when the target would accept a `prepare`, and `detail` follows A1-10. It is `null` when there
  is no answer (offline member, an older node, a timeout). `null` means unconfirmed, never refused: an online,
  unconfirmed member is offered. A positive refusal (`reason` not null) is shown as a disabled row with its reason. The
  target's `prepare` (P-31) remains the authority either way; a refused move returns its P-31 code in
  `node.agent.move`'s `move_aborted.refusal`.
- MT-9 (stage 2) Serving this method is the only time the holder sends `move_check` (A2-1): to members it sees online,
  at most once in flight per (agent, target), waiting at most 2 s in total. MT-2 still holds: nothing is dialled that
  the membership and carrier would not already reach.
- MT-6 `epoch` is the placement epoch the answer was read under and `heads` are the membership view's heads
  (lowercase hex, sorted). A client keeps a refusal on one target's row only while `epoch`, `heads` and that
  target's `online` are unchanged.
- MT-7 Read the placement and membership again after the presence read. A change of epoch, holder or heads in
  between answers `scope_changed`. A caller may simply ask again.
- MT-8 The presence read is bounded (5 s). A core that publishes no presence view in that time answers
  `presence_unavailable`; nothing is cached and a caller may ask again.

| Error | Meaning |
| --- | --- |
| `forbidden` | The transport denies the call and includes `capability` set to `admin.full`. |
| `Unknown method: node.move.targets` | The host has no registered handler for this method. |
| `forbidden: agent not in this device's scope` | The router rejects an agent outside the device's scope. |
| `permission_denied` | Pairing or unrestricted admin authorization is absent or lost. |
| `core_off` | No current running core, including replacement during the request. |
| `invalid_params` | The request is malformed. Supply only `agent_id`. |
| `not_holder` | The serving node has no active placement for the agent or is not its active holder. |
| `scope_changed` | The placement epoch, the holder or the membership heads changed during the request. |
| `presence_unavailable` | The core published no presence view within the bound (MT-8). |

The request, response and error samples sit beside this file (`request-v1.json`, `response-v1.json`,
`errors-v1.json`). See [Move check v1](../node/move-check-v1.md) for the move itself.
