# node.agent.takeover v1

Take over `agent_id` on this node by hand. The node claims the agent with `epoch_open {reason: takeover}` over its
copy of the canonical tip, installs the line, starts the runtime and becomes the holder. Success returns the new
`epoch` and the `uncertain` tool actions: calls that had started on the old holder's line and never reported a
result, so the user can see what may run again. A takeover is user-initiated: it ignores the failover mode, the
candidate list and the unreachable window, because the user, not the policy, decided. See
[Placement v1](../placement/placement-v1.md) P-45.

Only an authenticated, paired device with `admin.full` and no agent or conversation restrictions
can call this method. Both the control channel and the RPC stream check the capability before
dispatch. The handler verifies that the same endpoint still has unrestricted access. The core then requires the
node itself to be an active member holding `node.execute` and `node.takeover`.

| Error | When the host returns it |
| --- | --- |
| `forbidden` | The transport denies the call and includes `capability` set to `admin.full`. |
| `Unknown method: node.agent.takeover` | The host has no registered handler for this method. |
| `forbidden: agent not in this device's scope` | The router rejects an agent outside the device's scope. |
| `permission_denied` | The handler sees a scoped or unpaired caller, a lost grant or a changed endpoint. |
| `core_off` | No managed core is running, including when only loopback diagnostics are active. |
| `invalid_params` | Missing parameters, missing or non-string fields, extra fields or a blank `agent_id`. Supply only `agent_id`. |
| `unknown_agent` | This node holds no copy of the agent's log, so there is nothing to take over. |
| `already_holder` | This node already holds the agent, or is the target of a move that is still opening. |
| `no_takeover` | This node lacks the `node.takeover` capability. |
| `no_execute` | This node lacks `node.execute`. |
| `not_active` | This node is not an active member (revoked or rotated away). |
| `busy` | A move or another takeover of the agent is in progress on this node. |
| `quorum_unsupported` | The failover policy has a quorum; a manual takeover needs a certificate and is not built yet. |

`uncertain` is ordered by idempotency key. Each entry names the tool call and its conversation. An empty list means
no action was left unfinished. The same list is written into the `epoch_open` as `uncertain` (log v1 §3.4), so every
device reads it from the log.

See [Move check v1](../node/move-check-v1.md) for the neighbouring control methods.
