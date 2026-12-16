# `cron.trigger` v1

This authenticated `admin_rpc` requires `schedule.manage`.

Supply `task_id` to request an immediate run. The handler calls `cron_trigger` and
returns `found` and the native `task` object or null. On a host without placement
enforcement, an unscoped request for a missing task can return `found` false and
`task` null.

For an agent-scoped peer the router checks the native `cron_get` record before dispatch.
A foreign owner and an owner the host cannot determine both produce `success` false
with `forbidden: agent not in this device's scope`. On a host without a placement gate,
an unscoped peer skips this ownership check.

For a manual trigger on a host with placement enabled, the handler resolves the owner
from the native task record even for an unscoped peer. It checks placement for that
owner, then confirms the same owner and the caller's current authorization before
returning a refusal or invoking `cron_trigger`. A refusal stands. If placement allowed
the first check, the handler checks placement and authorization again after the
second owner read. Missing, inconsistent or unavailable ownership and revoked access
give the same scope denial. An authorized caller sees the placement refusal in the
existing `error` field. The handler never dispatches a refused trigger.

This check covers manual dispatch only. The native command takes a task ID and
cannot atomically compare the owner or epoch when the scheduler executes it.
If access changes during execution or the returned task has a different owner,
the handler withholds the result. This cannot undo an already dispatched run.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/cron.trigger/scoped-record-v1.json)
pins the complete request and response cases against the registered handler.
