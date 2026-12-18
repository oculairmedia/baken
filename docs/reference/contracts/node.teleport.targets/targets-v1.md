# node.teleport.targets v1

List the remote destinations for one conversation using the serving holder's current constellation.
[Teleport v1](../teleport-v1/teleport-v1.md) A-1 through A-5 define identities and scope.

| Method | Request | Result |
| --- | --- | --- |
| `node.teleport.targets` | `{agent_id, conversation_id}` | `{targets: [{device_id, connection_name, reachable, probe}]}` |

Both identifiers are required nonblank strings. The method accepts no route, address, target, membership
list or extra field. The named conversation must belong to the agent. The bare `default` denotes that
agent's default conversation. Only an authenticated, paired device with unrestricted `admin.full` may
use this method. The separate `teleport_probe` frame retains its `chat.read` requirement.

Read the active holder and verified roster from the running core. Return active members with both
`node.execute` and `store`, excluding the holder, in ascending lowercase hexadecimal node ID order.
An invite, an attempted or aborted join, and a retired or revoked key grant no eligibility. The
`device_id` is the 64-character node ID. The member's `connection_name` is display-only and may be
null. Neither a name nor an opaque connection hint identifies an endpoint. Loopback is a separate local
operation and never makes a remote destination eligible or supported.

A current authenticated session for the exact member may supply a fresh, correlated answer to a
`teleport_probe` for the requested runtime. No endpoint is dialed by this method. An answer for
loopback alone cannot establish remote support. A valid response sets `reachable` to true and places
its four booleans in `probe` (`supported`, `drains_accepted_inputs`, `idempotent_continuation`,
`transfers_terminal_consumers`). A reachable member that explicitly refuses has all four flags false.
Missing evidence, a failed or expired probe, a stale session or a mismatched reply yields
`reachable: false` and `probe: null`. This means reachability is unconfirmed. Without a session provider
every eligible row has that result. No response grants authority to move an agent.

Recheck the admin session, core identity, active placement and membership across probe work. Discard the
result on a change. A caller can retry discovery on the current holder.

| Error | Meaning |
| --- | --- |
| `permission_denied` | Pairing or unrestricted admin authorization is absent or lost. The router may deny an out-of-scope request earlier. |
| `core_off` | No current running core, including replacement during the request. |
| `invalid_params` | The request is malformed. |
| `unknown_conversation` | Ownership cannot be confirmed for the requested agent. |
| `not_holder` | The serving node has no active placement for the agent or is no longer the active holder. |
| `scope_changed` | The placement epoch or the authoritative membership snapshot changed. |

## Erratum (2026-12-18)

- The `teleport_probe` belongs to the holder ([teleport-v1](../teleport-v1/teleport-v1.md) R-1 and §5 row 1): it
  asks the source whether it can teleport this scope. A probe sent to a target member is answered truthfully with
  "not the holder" (§7 row 2), so the per-target rows above cannot report support until a holder-side probe exists.
- The execution picker does not read this method. Move now is the placement-v1 §5 move and reads
  [node.move.targets](../node.move.targets/targets-v1.md); this method keeps its teleport meaning only.
