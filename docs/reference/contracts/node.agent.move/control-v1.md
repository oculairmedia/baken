# node.agent.move v1

Move `agent_id` to the active member `target_node_id`. Concurrent requests for the same pair join one transfer. Success returns the new `epoch`. An aborted move returns `move_aborted` with `reason` and an ordered `detail` array. Missing ownership or target membership returns `not_holder` or `unknown_target`.

Only an authenticated paired device with `admin.full` and no agent or conversation restriction can call
this method. A scoped device or an unpaired bootstrap session receives `permission_denied`.
An authorized request receives `core_off` when no managed node is running, including loopback diagnostics.

See [Move check v1](../node/move-check-v1.md) for the payloads and the transfer protocol.
