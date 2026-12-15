# node.agent.adopt v1

Adopt an existing local agent with `agent_id`. A successful response contains `node_id` and the first `epoch`. An unknown agent returns `unknown_agent`. A retry can complete a local genesis left unfinished by runtime startup failure. Any other existing log returns `already_held`.

Only an authenticated, paired device with `admin.full` and no agent or conversation restrictions
can call this method. Both the control channel and the RPC stream check the capability before
dispatch. The handler verifies that the same endpoint still has unrestricted access.

| Error | When the host returns it |
| --- | --- |
| `forbidden` | The transport denies the call and includes `capability` set to `admin.full`. |
| `Unknown method: node.agent.adopt` | The host has no registered handler for this method. |
| `forbidden: agent not in this device's scope` | The router rejects an agent outside the device's scope. |
| `permission_denied` | The handler sees a scoped or unpaired caller, a lost grant or a changed endpoint. |
| `core_off` | No managed core is running, including when only loopback diagnostics are active. |
| `invalid_params` | Missing parameters, missing or non-string fields, extra fields or a blank `agent_id`. Supply only `agent_id`. |

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
