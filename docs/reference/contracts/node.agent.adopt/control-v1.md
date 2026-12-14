# node.agent.adopt v1

Adopt an existing local agent with `agent_id`. A successful response contains `node_id` and the first `epoch`. An unknown agent returns `unknown_agent`. A retry can complete a local genesis left unfinished by runtime startup failure. Any other existing log returns `already_held`.

Only an authenticated paired device with `admin.full` and no agent or conversation restriction can call
this method. A scoped device or an unpaired bootstrap session receives `permission_denied`.
An authorized request receives `core_off` when no managed node is running, including loopback diagnostics.

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
