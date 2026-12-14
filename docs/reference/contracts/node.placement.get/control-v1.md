# node.placement.get v1

Look up `agent_id` on the serving node. The result contains `placement`, `gate` and `node_id`. A missing agent log returns a null placement with the `ungoverned` gate.

Only an authenticated paired device with `admin.full` and no agent or conversation restriction can call
this method. A scoped device or an unpaired bootstrap session receives `permission_denied`.
An authorized request receives `core_off` when no managed node is running, including loopback diagnostics.

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
