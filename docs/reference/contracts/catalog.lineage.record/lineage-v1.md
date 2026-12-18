# catalog.lineage.record: lineage v1

- Method: `catalog.lineage.record` over the authenticated Iroh `admin_rpc` channel. Capability:
  `conversation.manage`, like `conversation.fork`. A host that serves it and `catalog.lineage.get`
  advertises `catalog_lineage_v1`.
- Contract: [catalog-v1 §6.4](../catalog-v1/catalog-v1.md#64-client-branches). The host's node, as the
  agent's holder, records a fork, edit, rerun or aside in the agent's catalog session tree. No client
  keeps a lineage of its own, and nothing a client kept before is migrated.
- Params: `{"agent_id", "conversation_id", "parent_id", "kind", "message_id"?}`; `kind` is `fork`,
  `edit`, `rerun` or `aside`. The host hands core-ffi `catalog_record_branch` the matching
  `BranchRequest`; `catalog-v1/lineage/branches.json` lists both forms per step.
- Result: `{"recorded"}`, false when the tree already held that exact branch.
- Errors: `invalid_params` (a missing, blank or unknown field; for an agent-scoped peer, a conversation
  the host does not record as the named agent's); `core_off` (no core node runs here); `not_holder`
  (this node does not hold the agent); `invalid_branch` (the catalog refused it: another kind, a
  self-parented branch, or a conversation already recorded under another parent or kind); the router's
  `forbidden: agent not in this device's scope`; the transport's `forbidden`; and
  `Unknown method: catalog.lineage.record` from a host that predates it.

Fixture: `catalog.lineage.record/lineage-v1.json`, run through the real routes and the full host router.
