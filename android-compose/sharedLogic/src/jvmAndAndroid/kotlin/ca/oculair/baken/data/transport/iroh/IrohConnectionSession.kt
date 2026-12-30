package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.api.ReplayedHostTurns
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.identity.IrohSessionGeneration
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Raw observer streams carry no generation on the wire. An existing stamp belongs to the local ready
 * session and must survive buffering. The engine's separate per-dial stamps apply only to its events.
 */
internal fun AppServerReceivedFrame.forObserverGeneration(generation: Long): AppServerReceivedFrame? =
    when (connectionGeneration) {
        null -> copy(connectionGeneration = generation)
        generation -> this
        else -> null
    }

/**
 * Owns work that is scoped to one logical Iroh connection session.
 *
 * A Ready handle receives a monotonically increasing generation. Observer ingestion
 * and reconnect viewer registration verify that generation before touching the
 * transport, so work started for a disconnected handle cannot affect its successor.
 */
internal class IrohConnectionSession(
    private val scope: CoroutineScope,
    private val ingestObserverFrame: suspend (AppServerReceivedFrame) -> Unit,
    private val resubscribe: suspend (IrohViewedConversation) -> Unit,
    private val replayedTurns: ReplayedHostTurns,
) {
    val serverTurns = ca.oculair.baken.data.transport.appserver.observation.ObservedServerTurns()
    private val generation = atomic(0L)
    val deviceStatuses get() = toolsets.deviceStatuses
    private val toolsets = ca.oculair.baken.data.transport.api.ToolsetStatusStore()

    /** Host-confirmed toolsets from this session's observer stream. */
    val toolsetStates get() = toolsets.states
    @Volatile
    private var observerJob: Job? = null
    private val stoppedObserverJobs = ConcurrentHashMap.newKeySet<Job>()
    @Volatile
    private var resubscribeJob: Job? = null
    @Volatile
    private var viewedConversation: IrohViewedConversation? = null

    @Volatile
    private var readyCapabilities: Set<String> = emptySet()

    /** Capabilities the host advertised for the current Ready handle; empty when not ready. */
    fun hostCapabilities(): Set<String> = readyCapabilities

    @Volatile
    private var readyTicket: String? = null

    /** The Ready handle's host node id (hex); null when not ready or unparseable. */
    fun hostNodeId(): String? = readyTicket?.let(::nodeIdOf)

    fun onReady(handle: IrohConnectionHandle) {
        readyCapabilities = handle.serverCapabilities.orEmpty()
        readyTicket = handle.ticket
        val readyGeneration = nextGeneration(readyCapabilities)
        startObserverIngest(handle, readyGeneration)
        reSubscribeViewedConversation(readyGeneration)
    }

    fun onNotReady() {
        stopSessionWork(SessionStopReason.ConnectionStateChanged)
    }

    /** Stops the observer before callers reset state it exclusively owns. */
    suspend fun stopAndJoin() {
        stopSessionWork(SessionStopReason.Disconnect)
        stoppedObserverJobs.toList().forEach { job ->
            job.join()
            stoppedObserverJobs.remove(job)
        }
    }

    private fun nextGeneration(capabilities: Set<String>? = null): IrohSessionGeneration {
        val next = generation.incrementAndGet()
        serverTurns.reset(next)
        toolsets.clear(next)
        replayedTurns.reset(next, capabilities)
        return IrohSessionGeneration(next)
    }

    private fun stopSessionWork(reason: SessionStopReason): Job? {
        readyCapabilities = emptySet()
        readyTicket = null
        nextGeneration()
        resubscribeJob?.cancel()
        resubscribeJob = null
        return stopObserverIngest(reason)
    }

    fun recordViewedConversation(conversation: IrohViewedConversation) {
        viewedConversation = conversation
    }

    fun currentViewedConversationId(): ConversationId? = viewedConversation?.id

    fun currentGeneration(): Long = generation.value

    private fun startObserverIngest(handle: IrohConnectionHandle, readyGeneration: IrohSessionGeneration) {
        val streamFrames = handle.effectiveObserverStreamFrames
        if (streamFrames == null) {
            stopObserverIngest(SessionStopReason.ObserverStreamUnavailable)
            Telemetry.event("IrohObserver", "ingest.unavailable", "sessionId" attr handle.sessionId)
            return
        }
        observerJob?.let { priorObserver ->
            priorObserver.cancel()
            stoppedObserverJobs.add(priorObserver)
        }
        Telemetry.event(
            "IrohObserver", "ingest.start",
            "sessionId" attr handle.sessionId,
            "generation" attr readyGeneration.toString(),
        )
        observerJob = scope.launch {
            runCatching {
                streamFrames.collect { received ->
                    if (!isCurrent(readyGeneration)) return@collect
                    val scoped = received.forObserverGeneration(readyGeneration.value) ?: return@collect
                    serverTurns.observe(scoped)
                    toolsets.observe(scoped, currentGeneration())
                    ingestObserverFrame(scoped)
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Telemetry.event(
                    "IrohObserver", "ingest.failed",
                    "error" attr (error.message ?: error.toString()),
                    "class" attr error::class.simpleName,
                )
            }
        }
    }

    private fun isCurrent(candidate: IrohSessionGeneration): Boolean = generation.value == candidate.value

    private fun stopObserverIngest(reason: SessionStopReason): Job? {
        val job = observerJob ?: return null
        observerJob = null
        stoppedObserverJobs.add(job)
        job.cancel()
        Telemetry.event("IrohObserver", "ingest.stop", "reason" attr reason.telemetryValue)
        return job
    }

    private data class ReSubscription(
        val conversation: IrohViewedConversation,
        val generation: IrohSessionGeneration,
    )

    private fun reSubscribeViewedConversation(readyGeneration: IrohSessionGeneration) {
        val conversation = viewedConversation ?: return
        val request = ReSubscription(conversation, readyGeneration)
        resubscribeJob?.cancel()
        resubscribeJob = scope.launch { runReSubscription(request) }
    }

    private suspend fun runReSubscription(request: ReSubscription) {
        if (!isCurrent(request.generation)) return
        Telemetry.event(
            "IrohObserver", "resubscribe.begin",
            "conversationId" attr request.conversation.id.value,
            "generation" attr request.generation.toString(),
        )
        resubscribeIfCurrent(request)
    }

    private suspend fun resubscribeIfCurrent(request: ReSubscription) {
        if (!isCurrent(request.generation)) return
        runCatching { resubscribe(request.conversation) }
            .onFailure { error -> reportResubscribeFailure(request, error) }
    }

    private fun reportResubscribeFailure(request: ReSubscription, error: Throwable) {
        if (error is CancellationException) throw error
        Telemetry.event(
            "IrohObserver", "resubscribe.failed",
            "conversationId" attr request.conversation.id.value,
            "error" attr (error.message ?: error.toString()),
            "class" attr error::class.simpleName,
        )
    }

    private enum class SessionStopReason(val telemetryValue: String) {
        ConnectionStateChanged("connection_state_changed"),
        Disconnect("disconnect"),
        ObserverStreamUnavailable("no_observer_stream"),
    }
}

/** The node id a dialed `iroh://` address names: the `<hex>@…` short form directly, else the parsed ticket's. */
private fun nodeIdOf(ticket: String): String? =
    shortFormNodeId(ticket) ?: parsedTicketNodeId(ticket)

/** `<64 hex>@host:port…`: the id is spelled out before the `@`. */
private fun shortFormNodeId(ticket: String): String? =
    ticket.substringBefore('@', missingDelimiterValue = "").takeIf(::isNodeIdHex)?.lowercase()

private fun parsedTicketNodeId(ticket: String): String? =
    runCatching { IrohDiagnostics.endpointIdHex(IrohAppServerTransportAdapter.parseIrohAddress(ticket).id()) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }

private fun isNodeIdHex(candidate: String): Boolean =
    candidate.length == NODE_ID_HEX_CHARS && candidate.all(::isHexDigit)

private fun isHexDigit(c: Char): Boolean = c.lowercaseChar() in HEX_DIGITS

private const val NODE_ID_HEX_CHARS = 64
private const val HEX_DIGITS = "0123456789abcdef"

/** A validated message-list route for the conversation currently viewed on this connection. */
internal data class IrohViewedConversation(
    val id: ConversationId,
    val messageListPath: String,
) {
    companion object {
        fun fromMessageListPath(path: String): IrohViewedConversation? {
            val marker = "/v1/conversations/"
            val start = path.indexOf(marker)
            if (start < 0) return null
            val id = path.substring(start + marker.length).substringBefore('/').substringBefore('?')
                .takeIf { it.isNotBlank() }
                ?: return null
            return IrohViewedConversation(ConversationId(id), path)
        }
    }
}
