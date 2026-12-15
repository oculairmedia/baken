# `cron.get` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `task_id`. The handler calls `cron_get` and returns `found` and `task`. A scoped
read checks ownership before the detail read. For an unscoped peer, an absent task
produces a successful result with `found` false and `task` null.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.get/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
