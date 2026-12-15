# `cron.update` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `task_id` and the fields to change. The handler forwards `name`, `description`,
`conversation_id`, `cron`, `timezone`, `recurring`, `prompt` and `scheduled_for` when supplied.
`recurring` accepts true or false. A supplied conversation also passes the conversation
scope check. A denied request never invokes `cron_update`.

The result contains the native `task` object or null. A native failure after admission
returns an RPC error with the native error text when available.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.update/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
