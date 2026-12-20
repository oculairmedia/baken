# node.placement.view v1

Read the serving host's snapshot for one agent. This method requires an authenticated
`chat.read` session authorized for the requested agent. It never dials a peer, starts a
move, or grants permission to execute. Mutating node methods still require `admin.full`.

Request: `{ "agent_id": "agent-example" }` with a nonblank agent ID.

The result contains `host_node_id` and optionally:

- `placement`: null or a record with `agent_id`, `state`, `epoch_n`, `epoch_claimant`,
  nullable `holder_node_id` and `holder_name`, `holder_online` (default true), nullable
  `holder_last_seen_ms` (offline only), and replication lag `behind` (default zero).
- `targets`: active members (default empty). Each has `node_id`, nullable display `name`,
  `online` (default false), `eligible` (default true; requires both `node.execute` and
  `store`), and optional `reason`. The serving host is online. Names are not addresses.

Absent nullable fields mean null. No credentials or endpoint addresses are returned.
A missing or stopped core returns `core_off`, a missing or blank ID returns
`invalid_params`, and an unauthenticated caller gets `unauthorized`. The router rejects
out-of-scope agents before dispatch. Clients hide unavailable placement data when the
host is disconnected, has no core, or does not implement this method.
