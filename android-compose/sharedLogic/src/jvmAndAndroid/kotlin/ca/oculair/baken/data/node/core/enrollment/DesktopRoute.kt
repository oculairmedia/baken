package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.Connection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class DesktopSessionEpoch

/** A verified receipt can survive a reconnect; the permission to use it cannot. */
internal class DesktopRoute(private val scope: CoroutineScope, private val withdraw: () -> Unit) : AutoCloseable {
    private class Session(val connection: Connection, val receipt: DesktopReceipt, val watcher: Job) {
        val epoch = DesktopSessionEpoch()
    }

    private var active: Session? = null
    private var closed = false

    @Synchronized
    fun activate(connection: Connection, receipt: DesktopReceipt): Boolean {
        if (closed || !scope.isActive || !connection.live()) return false
        if (active?.connection === connection) return active?.receipt == receipt
        val watcher = scope.launch { runCatchingCancellable { connection.closed() } }
        val session = Session(connection, receipt, watcher)
        val previous = active
        active = session
        previous?.watcher?.cancel()
        watcher.invokeOnCompletion { synchronized(this) { if (active === session) clear() } }
        return active === session
    }

    @Synchronized
    fun <T : Any> withCurrent(core: String, receipt: DesktopReceipt, authorized: Boolean, use: (DesktopSessionEpoch) -> T): T? {
        val session = active ?: return null
        val current = authorized && session.receipt == receipt
        if (!current || !session.watcher.isActive || !session.connection.live()) {
            clear()
            return null
        }
        return if (session.receipt.core == core) use(session.epoch) else null
    }

    @Synchronized
    fun clear(endpoint: String? = null) {
        val session = active ?: return
        if (endpoint != null && session.receipt.endpoint != endpoint) return
        active = null
        session.watcher.cancel()
        withdraw()
    }

    @Synchronized
    override fun close() {
        closed = true
        clear()
    }
}

internal fun Connection.live() = runCatching { closeReason() == null }.getOrDefault(false)
