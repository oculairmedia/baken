# `cron.trigger` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `task_id` to request an immediate run. The handler calls `cron_trigger` and
returns `found` and the native `task` object or null. An unscoped request for a missing
task can return `found` false and `task` null. A denied request never triggers a run.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.trigger/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
