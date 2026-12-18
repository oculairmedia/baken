# node.agent.move v1

Move `agent_id` to the active member `target_node_id`. Concurrent requests for the same pair join one transfer. Success returns the new `epoch`. An aborted move returns `move_aborted` with `reason` and an ordered `detail` array; when `reason` is `refused` it also carries `refusal`, the target's P-31 code (move-check-v1 NC-4). Missing ownership or target membership returns `not_holder` or `unknown_target`. A target that is an active member without `node.execute` and `store` returns `target_ineligible`, and a holder already moving the agent to another target returns `busy` (NC-5).

Only an authenticated, paired device with `admin.full` and no agent or conversation restrictions
can call this method. Both the control channel and the RPC stream check the capability before
dispatch. The handler verifies that the same endpoint still has unrestricted access.

| Error | When the host returns it |
| --- | --- |
| `forbidden` | The transport denies the call and includes `capability` set to `admin.full`. |
| `Unknown method: node.agent.move` | The host has no registered handler for this method. |
| `forbidden: agent not in this device's scope` | The router rejects an agent outside the device's scope. |
| `permission_denied` | The handler sees a scoped or unpaired caller, a lost grant or a changed endpoint. |
| `core_off` | No managed core is running, including when only loopback diagnostics are active. |
| `invalid_params` | Missing parameters, missing or non-string fields, extra fields or a blank `agent_id`. Supply only `agent_id` and `target_node_id`. |

An empty `target_node_id` cannot identify an active member. An active holder returns `unknown_target` for that value.

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
