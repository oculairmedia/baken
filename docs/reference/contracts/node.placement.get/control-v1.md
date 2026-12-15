# node.placement.get v1

Look up `agent_id` on the serving node. The result contains `placement`, `gate` and `node_id`. A missing agent log returns a null placement with the `ungoverned` gate.

Only an authenticated, paired device with `admin.full` and no agent or conversation restrictions
can call this method. Both the control channel and the RPC stream check the capability before
dispatch. The handler verifies that the same endpoint still has unrestricted access.

| Error | When the host returns it |
| --- | --- |
| `forbidden` | The transport denies the call and includes `capability` set to `admin.full`. |
| `Unknown method: node.placement.get` | The host has no registered handler for this method. |
| `forbidden: agent not in this device's scope` | The router rejects an agent outside the device's scope. |
| `permission_denied` | The handler sees a scoped or unpaired caller, a lost grant or a changed endpoint. |
| `core_off` | No managed core is running, including when only loopback diagnostics are active. |
| `invalid_params` | Missing parameters, missing or non-string fields, extra fields or a blank `agent_id`. Supply only `agent_id`. |

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
