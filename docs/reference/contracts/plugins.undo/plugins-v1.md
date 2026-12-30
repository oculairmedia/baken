# Plugin undo v1

`plugins.undo` takes `plugin_id` and returns the installed plugin list after restoring the previous version. An unknown
app or a consumed undo returns `refused: nothing to undo`. The restored version and audit history are part of the response.

The connection requires `admin.full` before dispatch. `IrohPeerCapabilitiesTest.pluginManagementIsAdminFullWhileALiveViewNeedsOnlyChat`
covers refusal for a desktop peer, including `plugins.undo`.
