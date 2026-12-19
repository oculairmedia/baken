package ca.oculair.baken.desktop.workspace

import ca.oculair.baken.data.memory.memfs.AppServerMemfsSource
import ca.oculair.baken.data.memory.memfs.MemfsSource

/** letta-mobile-bzvro.24: the MemFS browser's source on the desktop's direct App Server session. */
internal fun DesktopWorkspaceSources.memfs(): MemfsSource =
    AppServerMemfsSource(client = ::client, events = events, requestId = ::requestId)
