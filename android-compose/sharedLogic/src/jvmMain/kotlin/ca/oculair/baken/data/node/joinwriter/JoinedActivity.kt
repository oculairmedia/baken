package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.joinwriter.turn.JoinedSocket
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.observation.HostActivity
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Fail closed until each on-disk runtime is observed on the current socket. */
internal class JoinedActivity(
    backend: Path,
    private val client: HttpClient,
    private val uri: URI,
    private val token: String,
    private val alive: () -> Boolean,
    private val scanClockNanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val lock = Any()
    private val turns = HostActivity()
    private val scopes = mutableMapOf<AppServerRuntimeScope, ScopeSync>()
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "joined-activity").apply { isDaemon = true }
    }
    private val opened = CompletableFuture<Unit>()
    private val reconnect = JoinedBackoff()
    private var connection: JoinedSocket? = null
    private val reader = JoinedScopeReader(backend)
    private val scanSchedule = JoinedScanSchedule()
    private var listing: JoinedScopeListing? = null
    private var loggedUnreadable = false
    private var generation = 0L
    private var closed = false

    private var target: String? = null

    /** Starts observing. With [forMove] only that agent's chats are asked, and nobody waits for the connection. */
    fun start(deadline: Long = 0, forMove: String? = null) {
        target = forMove
        executor.scheduleWithFixedDelay(::tick, 0, 50, TimeUnit.MILLISECONDS)
        if (forMove == null) opened.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    }

    fun busy(agent: String): Boolean = synchronized(lock) {
        if (closed || !alive()) return@synchronized true
        val snapshot = listing ?: return@synchronized true
        if (connection?.socket == null || agent in snapshot.blocked) return@synchronized true
        val known = scopes.entries.filter { (scope, state) -> scope.agentId == agent && state.present }
        if (known.isEmpty()) scanSchedule.request()
        known.isEmpty() || known.any { (scope, state) -> state.busy || turns.busy(scope) }
    }

    private fun tick() {
        val now = System.nanoTime()
        scanIfDue(scanClockNanos())
        synchronized(lock) {
            if (closed) return
            if (!alive()) return close()
            val current = connection
            if (current == null) {
                if (reconnect.ready(now)) connect()
            } else {
                pump(current)
            }
        }
    }

    private fun scanIfDue(now: Long) {
        if (!scanSchedule.take(now)) return
        val snapshot = runCatching { reader.scan() }.getOrNull()
        synchronized(lock) { if (!closed) applyListing(snapshot) }
    }

    private fun applyListing(snapshot: JoinedScopeListing?) {
        listing = snapshot
        if (snapshot == null) return
        if (snapshot.unreadable > 0 && !loggedUnreadable) {
            logger.warning("Skipped ${snapshot.unreadable} unreadable joined backend records")
            loggedUnreadable = true
        }
        snapshot.scopes.filter { target == null || it.agentId == target }.forEach { scopes.getOrPut(it) { ScopeSync() } }
        scopes.forEach { (scope, state) ->
            state.updatePresence(scope in snapshot.scopes, turns.hasRunningTurn(scope), turns.busy(scope))
        }
    }

    private fun pump(source: JoinedSocket) {
        if (connection !== source || source.socket == null) return
        val now = System.nanoTime()
        expireAndPrune(now)
        var pending = scopes.values.count { it.pending }
        while (connection === source && source.canSend && pending < MAX_PENDING_SYNCS) {
            val (scope, state) = scopes.entries.firstOrNull { it.value.ready(now) } ?: return
            val command = AppServerCommand.Sync(scope, state.begin(now), recoverApprovals = false, forceDeviceStatus = true)
            source.send(AppServerProtocol.encodeCommand(command))
            pending++
        }
    }

    private fun expireAndPrune(now: Long) {
        scopes.values.forEach { it.expire(now) }
        scopes.entries.removeIf { (scope, state) ->
            val drop = !state.present && !state.pending
            if (drop) turns.forget(scope)
            drop
        }
    }

    private fun sendReady(source: JoinedSocket): Unit = synchronized(lock) { pump(source) }

    private fun connect() {
        val next = JoinedSocket(::connected, ::receive, ::lost, ::sendReady)
        connection = next
        runCatching {
            next.handshake = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $token").buildAsync(uri, next)
            next.handshake?.whenComplete { _, error -> if (error != null) lost(next) }
        }.onFailure { lost(next) }
    }

    private fun connected(source: JoinedSocket, socket: WebSocket): Unit = synchronized(lock) {
        if (connection !== source) {
            socket.abort()
            return@synchronized
        }
        source.socket = socket
        opened.complete(Unit)
        socket.request(1)
        pump(source)
    }

    private fun receive(source: JoinedSocket, received: AppServerReceivedFrame): Unit = synchronized(lock) {
        if (connection !== source) return@synchronized
        val frame = received.frame
        val scope = frame.runtime?.copy(actingUserId = null) ?: return@synchronized
        if (target != null && scope.agentId != target) return@synchronized
        val state = scopes.getOrPut(scope) { ScopeSync(discoveredOnStream = true) }
        if (state.present) turns.observe(received.copy(connectionGeneration = generation))
        when (frame) {
            is AppServerInboundFrame.UpdateDeviceStatus -> state.processes(frame)
            is AppServerInboundFrame.UpdateSubagentState -> state.subagents()
            is AppServerInboundFrame.UpdateLoopStatus -> state.loop(frame)
            is AppServerInboundFrame.SyncResponse -> {
                if (state.answer(frame, requireWorkers = target != null)) reconnect.reset()
                pump(source)
            }
            else -> Unit
        }
    }

    private fun lost(source: JoinedSocket): Unit = synchronized(lock) {
        if (connection !== source) return@synchronized
        connection = null
        source.close()
        turns.reset(++generation)
        scopes.replaceAll { _, state -> state.newGeneration() }
        reconnect.defer(System.nanoTime())
    }

    override fun close(): Unit = synchronized(lock) {
        closed = true
        val current = connection
        connection = null
        current?.close()
        opened.cancel(false)
        executor.shutdownNow()
    }
}

private const val MAX_PENDING_SYNCS = 32
private val logger = Logger.getLogger(JoinedActivity::class.java.name)
