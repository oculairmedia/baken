# `schedule.delete` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `schedule_id`. The handler passes this ID as `task_id` to `cron_delete`.
A successful deletion returns `deleted` true and `id` equal to the requested schedule ID.
For an unscoped peer, a native reply with `found` false produces the error
`scheduled message <schedule_id> not found`. A denied request never invokes `cron_delete`.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/schedule.delete/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
