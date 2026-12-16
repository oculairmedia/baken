# `schedule.get` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `schedule_id`. The handler passes this ID as `task_id` to `cron_get`.
The optional `agent_id` must match the returned task. A missing task after admission
or a mismatched filter returns `scheduled message <schedule_id> not found`.

The result has `id`, `agent_id`, `message`, `next_scheduled_time` and `schedule`.
The first nonempty prompt or description, falling back to the task name, supplies the
single user message. `next_scheduled_time` retains `scheduled_for` or null. A recurring
schedule carries `type` of `recurring` and `cron_expression`. A one-time schedule carries
`type` of `one-time` and, for a parseable timestamp, `scheduled_at` in epoch seconds.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. An unscoped peer skips this
ownership check.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/schedule.get/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
