# `schedule.list` v1

This authenticated `admin_rpc` requires `schedule.manage`.

The host forwards the optional `agent_id` filter to `cron_list`. An out-of-scope filter
is denied before the native read. An unscoped peer sees all returned task objects.
For a scoped peer the host keeps only tasks whose `agent_id` is in scope, excluding
unknown owners. It applies the cursor and page size to the visible rows in native order.

`after` names the last visible task already read. A missing, unknown or hidden cursor
starts at the first visible row. `limit` accepts an integer or decimal integer string.
A negative value becomes zero. Omitting the limit returns the remaining visible rows.

The result contains `scheduled_messages` in the [schedule.get](../schedule.get/scoped-record-v1.md)
shape and `has_next_page`, which is true only when another visible row follows the page.

The [shared v1 fixture](../../../../android-compose/sharedLogic/src/commonTest/resources/contracts/schedule.list/scoped-list-v1.json)
pins the complete request and response cases against the registered handler.
