# `block.get` v1

This authenticated `admin_rpc` requires `memory.read`.

Supply `block_id` to read a system memory file. Its ID is `block-` followed by the first 24
hex digits of SHA-256 over the UTF-8 string `<agent_id>:<label>`. The host resolves the owner
from its memory index. A supplied `agent_id` cannot change that owner.

The result is the complete projected block. The fixture pins `id`, `label`, `value`, the
5,000-character `limit` field and the remaining metadata, including explicit nulls.
An unscoped lookup for an absent block returns the error `block <block_id> not found`.

For an agent-scoped peer the router checks the block index before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/block.get/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
