# `block.list` v1

This authenticated `admin_rpc` requires `memory.read`.

The host lists system memory files in descending order of agent record modification time,
then by label within each agent. For a scoped peer the host first restricts that index to
the allowed agents. Only then does it count records and apply the requested window. An empty
agent scope yields no blocks. An unscoped peer sees the full index.

`offset` defaults to zero and cannot be negative. `limit` defaults to 50 and is clamped to
1 through 200. Both accept integers or decimal integer strings. Each entry in `blocks` has
the [block.get](../block.get/scoped-record-v1.md) shape. The result also carries the effective
`offset`, `limit`, visible `total` and `has_more`. The host may stop the page early to keep it
within a byte budget. Advance by the number of returned blocks while `has_more` is true.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/block.list/scoped-list-v1.json)
pins the complete request and response cases against the registered handler.
