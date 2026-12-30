package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnJournal
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS

internal interface JoinedChild : AutoCloseable {
    val isAlive: Boolean
    val holderTurns: JoinedTurnJournal? get() = null
    suspend fun runTurn(request: HolderTurnFrame.Request, accepted: suspend () -> Unit): List<HolderTurnFrame> =
        listOf(HolderTurnFrame.Failed(request.id, "child unavailable"))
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
        val childStarting: Boolean = false,
    )

    internal class Start {
        val finished = CountDownLatch(1)
        @Volatile var cancelled = false
    }

    @Volatile private var child: AutoCloseable? = null
    @Volatile private var starting: Start? = null
    @Volatile private var retired = false
    private val shutdown = Any()
    @Volatile private var needsStop = false

    fun turnChild(): JoinedChild? = (child as? JoinedChild)?.takeIf { !needsStop && it.isAlive }

    fun snapshot(): Facts {
        val process = child
        val alive = process != null && (process as? JoinedChild)?.isAlive != false
        return Facts(owned(), running(), !retired && current(), alive, runtime, childStarting = starting != null)
    }

    @Synchronized
    fun reserve(): Start? {
        if (child != null || starting != null || !authorized()) return null
        return Start().also { starting = it }
    }

    private fun authorized() = !retired && owned() && running() && current()

    @Synchronized
    fun publish(start: Start, process: AutoCloseable): Boolean {
        if (start.cancelled || !authorized()) return false
        child = process
        return true
    }

    fun launch(
        start: Start,
        accept: (AutoCloseable) -> Boolean,
        failed: (Exception) -> Unit,
        closeFailed: (Throwable) -> Unit = { throw it },
    ) {
        try {
            val process = runCatching(launch).getOrElse { error ->
                if (error !is Exception) throw error
                failed(error)
                return
            }
            var accepted = false
            try {
                accepted = accept(process)
            } finally {
                if (!accepted) runCatching { discard(process) }.onFailure(closeFailed)
            }
        } finally {
            synchronized(this) { starting = null }
            start.finished.countDown()
        }
    }

    private fun discard(process: AutoCloseable) {
        // Keep ownership if close fails; a fence must retry rather than report success.
        runCatching(process::close).onFailure {
            synchronized(this) {
                needsStop = true
                child = process
            }
        }.getOrThrow()
    }

    @Synchronized
    fun cancelStart(): Start? = starting?.also { it.cancelled = true }

    fun publishedStop(): (() -> Unit)? = child?.let { process ->
        { synchronized(shutdown) { if (child === process) published.stopChild(process) } }
    }

    fun start(held: () -> Boolean) {
        check(held())
        val start = checkNotNull(reserve())
        var accepted = false
        launch(start, { process -> (held() && publish(start, process)).also { accepted = it } }, { throw it })
        check(accepted)
    }

    private val published = PublishedChild()
    val reapExited = published::reapExited
    val stopPublished = published::stopPublished

    private inner class PublishedChild {
        fun reapExited(onExit: () -> Unit) = synchronized(shutdown) {
            val process = child ?: return@synchronized
            val exited = (process as? JoinedChild)?.isAlive == false
            if (!needsStop && !exited) return@synchronized
            val wasPending = needsStop
            stopChild(process)
            if (!wasPending) onExit()
        }

        fun stopPublished() = synchronized(shutdown) { child?.let(::stopChild); Unit }

        fun stopChild(process: AutoCloseable) {
            needsStop = true
            process.close()
            synchronized(this@JoinedWriter) {
                needsStop = false
                child = null
            }
        }
    }

    fun drain(start: Start?, timeoutMs: Long? = null) {
        if (start != null) {
            if (timeoutMs == null) start.finished.await()
            else check(start.finished.await(timeoutMs, MILLISECONDS)) { "joined writer start did not stop before checkpoint" }
        }
        stopPublished()
    }

    override fun close() {
        val pending = synchronized(this) {
            retired = true
            cancelStart()
        }
        drain(pending)
    }
}

internal fun JoinedWriter.beforeRelease(release: () -> Unit) {
    drain(cancelStart())
    release()
}
