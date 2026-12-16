# `cron.delete` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `task_id` to remove a task. The handler calls `cron_delete` and returns the native
`found` flag. An unscoped delete of an absent task can succeed with `found` false.
A denied request never invokes `cron_delete`.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.delete/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
