package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.data.node.membership.EnrollmentRecord
import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.Connection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A verified receipt can survive a reconnect; the permission to use it cannot. */
internal class DesktopRoute(private val scope: CoroutineScope, private val withdraw: () -> Unit) : AutoCloseable {
    private class Session(val connection: Connection, val record: EnrollmentRecord, val watcher: Job)

    private var active: Session? = null
    private var closed = false

    @Synchronized
    fun activate(connection: Connection, record: EnrollmentRecord): Boolean {
        if (closed || !scope.isActive || !connection.live()) return false
        if (active?.connection === connection) return active?.record == record
        val watcher = scope.launch { runCatchingCancellable { connection.closed() } }
        val session = Session(connection, record, watcher)
        val previous = active
        active = session
        previous?.watcher?.cancel()
        watcher.invokeOnCompletion { synchronized(this) { if (active === session) clear() } }
        return active === session
    }

    @Synchronized
    fun permits(core: String, record: EnrollmentRecord?, authorized: Boolean): Boolean {
        val session = active ?: return false
        val current = authorized && session.record == record
        if (!current || !session.connection.live()) {
            clear()
            return false
        }
        return session.record.key.core.hex == core
    }

    @Synchronized
    fun clear(endpoint: String? = null) {
        val session = active ?: return
        if (endpoint != null && session.record.key.consent.endpoint.value != endpoint) return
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
