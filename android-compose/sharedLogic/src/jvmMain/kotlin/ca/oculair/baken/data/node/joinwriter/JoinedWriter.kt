package ca.oculair.baken.data.node.joinwriter

internal interface JoinedChild : AutoCloseable {
    val isAlive: Boolean
}

internal class JoinedWriter(
    private val runtime: String,
    private val owned: () -> Boolean,
    private val running: () -> Boolean,
    private val current: () -> Boolean,
    private val launch: () -> AutoCloseable,
) : AutoCloseable {
    internal data class Facts(
        val rootOwned: Boolean,
        val coreRunning: Boolean,
        val receiptCurrent: Boolean,
        val childRunning: Boolean,
        val runtimeVersion: String,
        val placementKnown: Boolean = false,
        val launchFailures: Int = 0,
    )

    @Volatile private var child: AutoCloseable? = null
    @Volatile private var retired = false

    fun snapshot(): Facts {
        val process = child
        val alive = process != null && (process as? JoinedChild)?.isAlive != false
        return Facts(owned(), running(), !retired && current(), alive, runtime)
    }

    private fun exited() = (child as? JoinedChild)?.isAlive == false

    @Synchronized
    fun reapExited(): Boolean {
        if (!exited()) return false
        stop()
        return true
    }

    @Synchronized
    fun start(held: () -> Boolean) {
        check(child == null && !retired && owned() && running() && current() && held())
        child = launch()
        runCatching { check(current() && held()) }.onFailure { stop() }.getOrThrow()
    }

    @Synchronized
    fun beforeRelease(release: () -> Unit) {
        stop()
        release()
    }

    private fun stop() {
        child?.close()
        child = null
    }

    @Synchronized
    override fun close() {
        retired = true
        stop()
    }
}
