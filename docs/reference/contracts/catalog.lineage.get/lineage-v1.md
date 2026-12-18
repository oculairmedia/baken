# catalog.lineage.get: lineage v1

- Method: `catalog.lineage.get` over the authenticated Iroh `admin_rpc` channel. Capability:
  `chat.read`, like `conversation.list`. Advertised with `catalog_lineage_v1`.
- Contract: [catalog-v1 §6.4](../catalog-v1/catalog-v1.md#64-client-branches). Reads the agent's session
  tree from this node's replica (found through the constellation directory) and answers every node that
  has a parent: client branches, subagent conversations and memory divergences.
- Params: `{"agent_id"}`.
- Result: `{"agent_id", "available", "branches": [{"conversation_id", "parent_id", "kind", "divergence"?}]}`,
  sorted by conversation id. `available` is false, with no branches, while the tree has not reached this node.
- `divergence` (additive, on `kind: divergence` only, absent from a host that predates it or a node whose
  detail lacks it): `{"branch_conversation_id", "stranded_holder", "stranded_holder_name"?, "detected_by",
  "detected_at_ms"}`. `branch_conversation_id` is `local-conv-<conversation_id>` (log-v1 §8.2), the
  conversation holding the stranded line; `stranded_holder` is the node, hex, that wrote it, named by
  `stranded_holder_name` when this node's membership view names it; `detected_by` and `detected_at_ms` are
  the catalog detail's `detectedBy` and `detectedAtMs`. Clients show the parent on the branch conversation.
- Errors: `invalid_params` (a missing, blank or unknown field); `core_off`; the router's
  `forbidden: agent not in this device's scope`; the transport's `forbidden`; and
  `Unknown method: catalog.lineage.get` from a host that predates it.

Fixture: `catalog.lineage.get/lineage-v1.json`, run through the real routes and the full host router.
`catalog-v1/lineage/divergence.json` is a two-node divergence: `CatalogLineageRoutesTest` answers its
`expectedResult` from the core-generated agent view and the membership names, and `ShellDivergenceForkTest`
(sharedUI jvmTest) renders that answer as both lines in the shared session tree.
