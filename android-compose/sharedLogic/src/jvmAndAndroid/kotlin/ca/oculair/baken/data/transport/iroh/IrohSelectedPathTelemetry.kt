package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import computer.iroh.PathSnapshot
import java.util.concurrent.atomic.AtomicReference

/** Only the path kind and the fixed trigger leave the process-local selection check. */
internal class IrohSelectedPathTelemetry {
    private data class SelectionKey(private val id: String, private val address: String) {
        override fun toString(): String = "<private path>"
    }

    private val lastSelected = AtomicReference<SelectionKey?>(null)

    fun onConnect(paths: List<PathSnapshot>) = report(paths, connected = true)

    fun onPathsChanged(paths: List<PathSnapshot>) = report(paths, connected = false)

    private fun report(paths: List<PathSnapshot>, connected: Boolean) {
        val selected = paths.firstOrNull { it.isSelected } ?: paths.firstOrNull()
        val key = SelectionKey(selected?.id.orEmpty(), selected?.remoteAddr.orEmpty())
        val previous = lastSelected.getAndSet(key)
        if (!connected && previous == key) return

        val kind = selected?.let { IrohDiagnostics.pathKind(it.isRelay, it.isIp) } ?: "unknown"
        Telemetry.event(
            "IrohSupervisor", "path.selected",
            "trigger" attr (if (connected) "connect" else "path_change"),
            "pathKind" attr kind,
        )
    }
}
