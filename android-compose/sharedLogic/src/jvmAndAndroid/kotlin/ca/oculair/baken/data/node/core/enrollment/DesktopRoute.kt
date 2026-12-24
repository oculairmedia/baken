package ca.oculair.baken.data.node.core.enrollment

import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.Connection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One-way fence. Never call the route, block or suspend from inside an admission. */
internal class DesktopSessionEpoch {
    private val termination = MutableStateFlow(false)
    val ended = termination.asStateFlow()

    /** Linearizes short local admissions against route loss. Null means refused. */
    @Synchronized
    fun <T : Any> admit(action: () -> T): T? = if (termination.value) null else action()

    /** End before withdrawal callbacks; observers only schedule asynchronous cleanup. */
    @Synchronized
    fun end() {
        termination.value = true
    }
}

/** A verified receipt can survive a reconnect; the permission to use it cannot. */
internal class DesktopRoute(private val scope: CoroutineScope, private val withdraw: () -> Unit) : AutoCloseable {
    private class Session(val connection: Connection, val receipt: DesktopReceipt, val watcher: Job, val epoch: DesktopSessionEpoch)

    private var active: Session? = null
    private var closed = false

    @Synchronized
    fun activate(
        connection: Connection,
        receipt: DesktopReceipt,
        epoch: DesktopSessionEpoch? = null,
    ): Boolean {
        if (closed || !scope.isActive || !connection.live() || epoch?.ended?.value == true) return false
        if (active?.connection === connection) return active?.receipt == receipt && (epoch == null || active?.epoch === epoch)
        if (epoch != null && epoch === active?.epoch) return false
        val watcher = scope.launch { runCatchingCancellable { connection.closed() } }
        val session = Session(connection, receipt, watcher, epoch ?: DesktopSessionEpoch())
        clear()
        active = session
        watcher.invokeOnCompletion { synchronized(this) { if (active === session) clear() } }
        return active === session
    }

    @Synchronized
    fun <T : Any> withCurrent(core: String, receipt: DesktopReceipt, authorized: Boolean, use: (DesktopSessionEpoch) -> T): T? {
        val session = active ?: return null
        val current = authorized && session.receipt == receipt && !session.epoch.ended.value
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
        session.epoch.end()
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
