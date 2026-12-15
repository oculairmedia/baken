# `cron.list` v1

This authenticated `admin_rpc` requires `schedule.manage`.

The host forwards optional `agent_id` and `conversation_id` filters to `cron_list`.
Filters outside the peer’s agent scope fail before the native call. The result contains
`tasks`, an array in native order. An absent native task list becomes an empty array.
This method has no cursor, limit or total.

A scoped peer sees a task only when its `agent_id` or `agentId` names an allowed agent.
If both fields appear they must agree. Missing, blank, null, conflicting and non-string
owners, and rows that are not objects, are excluded. An unscoped peer receives the native
rows unchanged.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.list/scoped-list-v1.json)
pins the complete request and response cases against the registered handler.
