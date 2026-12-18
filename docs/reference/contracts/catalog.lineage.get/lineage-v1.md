# catalog.lineage.get: lineage v1

- Method: `catalog.lineage.get` over the authenticated Iroh `admin_rpc` channel. Capability:
  `chat.read`, like `conversation.list`. Advertised with `catalog_lineage_v1`.
- Contract: [catalog-v1 §6.4](../catalog-v1/catalog-v1.md#64-client-branches). Reads the agent's session
  tree from this node's replica (found through the constellation directory) and answers every node that
  has a parent: client branches, subagent conversations and memory divergences.
- Params: `{"agent_id"}`.
- Result: `{"agent_id", "available", "branches": [{"conversation_id", "parent_id", "kind"}]}`, sorted by
  conversation id. `available` is false, with no branches, while the tree has not reached this node.
- Errors: `invalid_params` (a missing, blank or unknown field); `core_off`; the router's
  `forbidden: agent not in this device's scope`; the transport's `forbidden`; and
  `Unknown method: catalog.lineage.get` from a host that predates it.

Fixture: `catalog.lineage.get/lineage-v1.json`, run through the real routes and the full host router.
