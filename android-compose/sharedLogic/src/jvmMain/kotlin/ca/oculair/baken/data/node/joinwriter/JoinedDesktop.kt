package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.joinwriter.turn.HolderExecutor
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.MANAGED_WRITER_RESERVATION
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.device.JoinedReceipt
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.core.runtime.JoinedPins
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class JoinedDesktop(
    private val root: JoinedRoot,
    private val packageDir: File,
    private val launch: (Map<String, String>, TurnLedgerRegistry) -> AutoCloseable,
    private val peer: String,
    private val loopback: Boolean = false,
    private val runtimeVersion: String? = null,
) {
    private lateinit var core: AlwaysOnCore
    private lateinit var session: JoinedSession
    private val watches = mutableListOf<Job>()

    /** A failed attempt is retired: create fresh bindings and a new desktop before retrying. */
    suspend fun start(
        scope: CoroutineScope,
        device: JoiningDevice,
        bindings: CoreNodeRuntimeBindings,
        library: File,
    ): CoreNodeHandle {
        check(root.owned && !::core.isInitialized)
        val receipt = device.committed(root.path.resolve("device").toFile())
        val registry = requireNotNull(bindings.turns as? TurnLedgerRegistry)
        bindings.reserve(reservation(receipt), root.profileEnvironment())
        val pins = JoinedPins(receipt)
        val network = HeadlessCoreNetwork(
            root.path.resolve("device/keys").toFile(), "0.0.0.0:0", pins, loopback,
        )
        val signals = PlatformSignals(flowOf(true), emptyFlow())
        core = AlwaysOnCore(scope, bindings, root.store.toFile(), library, signals, network)
        val (node, writer) = rollbackJoinedStart(core::shutdown) {
            val node = core.startJoined()
            val writer = JoinedWriter(runtimeVersion ?: joinedRuntime(packageDir), { root.owned }, { node.isRunning }, receipt.current) {
                val environment = root.environment() + bindings.profileLaunchEnvironment()
                launch(environment + ("LETTA_LOCAL_BACKEND_DIR" to root.backend.toString()), registry)
            }
            core.connectMember(peer, null)
            node to writer
        }
        session = JoinedSession(writer, records = root.holderRecords, ownerScope = scope)
        session.bindPlacements(registry, receipt.self)
        watches += scope.launch {
            node.membershipViews().collect { view ->
                if (view.members.none { it.nodeId == receipt.self && it.status == MemberStatus.ACTIVE }) session.close()
                else session.membershipChanged()
            }
        }
        val changed = Channel<Unit>(Channel.CONFLATED)
        watches += scope.launch {
            node.localPlacementViews().catch { }.collect { changed.trySend(Unit) }
            changed.trySend(Unit)
        }
        watches += scope.launch(Dispatchers.IO) {
            while (isActive) {
                // A coalesced stream row cannot prove that it was read after the move fence, so the
                // stream only wakes this read. One read derives every log: poll only during a move.
                session.refreshPlacements {
                    node.localPlacementsOrNull()?.also { rows ->
                        rows.forEach { row ->
                            val agent = row.agentId
                            val epoch = row.epochN
                            val settled = row.state == "active" && !row.moveInProgress && !row.recovering
                            if (agent != null && epoch != null && settled) {
                                root.holderRecords.retireBefore(AgentId(agent), epoch)
                            }
                        }
                    }
                }
                withTimeoutOrNull(if (session.moving) MOVE_POLL_MS else IDLE_POLL_MS) { changed.receive() }
            }
        }
        watches += scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(250)
                session.tick()
            }
        }
        return node
    }

    private fun reservation(receipt: JoinedReceipt): ScratchWriter {
        val file = root.path.resolve(MANAGED_WRITER_RESERVATION)
        val genesis = receipt.bootstrap.bufferedReader().use { it.readLine() }
        val text = listOf(root.backend.toString(), genesis, receipt.self).joinToString("\n")
        if (Files.notExists(file)) Files.writeString(file, text, CREATE_NEW)
        return ScratchWriter.reserved(root.path.toFile(), receipt.bootstrap, receipt.self) {
            check(root.owned && receipt.current())
        }
    }

    internal fun holderExecutor(): HolderExecutor? = if (::session.isInitialized) session.turnExecutor else null

    internal fun holderActive(): Boolean = ::session.isInitialized && session.reservations.holderActive()

    fun onActive() = session.onActive(startImmediately = false)
    fun onClose() = session.onClose()
    fun snapshot() = session.snapshot()
    internal fun heldAgents() = session.heldAgents

    suspend fun close(releaseRoot: Boolean = true) {
        try {
            if (::session.isInitialized) session.close()
        } finally {
            try {
                watches.forEach { it.cancelAndJoin() }
            } finally {
                if (::core.isInitialized) core.shutdown()
            }
        }
        if (releaseRoot) root.close()
    }
}

private const val MOVE_POLL_MS = 250L
private const val IDLE_POLL_MS = 5_000L

private suspend fun CoreNodeHandle.localPlacementsOrNull() = runCatching { localPlacements() }.getOrElse {
    if (it !is Exception || it is CancellationException) throw it
    null
}

internal suspend fun <T> rollbackJoinedStart(stop: suspend () -> Unit, start: suspend () -> T): T =
    runCatching { start() }.getOrElse { original ->
        withContext(NonCancellable) {
            runCatching { stop() }.exceptionOrNull()?.let { if (it !== original) original.addSuppressed(it) }
        }
        throw original
    }
