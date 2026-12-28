package ca.oculair.baken.data.node.joinwriter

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

internal class JoinedDesktop(
    private val root: JoinedRoot,
    private val packageDir: File,
    private val launch: (Map<String, String>, TurnLedgerRegistry) -> AutoCloseable,
    private val peer: String,
    private val loopback: Boolean = false,
) {
    private lateinit var core: AlwaysOnCore
    private lateinit var session: JoinedSession
    private val watches = mutableListOf<Job>()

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
        val pins = JoinedPins(receipt.self, receipt.host, receipt.current, receipt::key)
        val network = HeadlessCoreNetwork(
            root.path.resolve("device/keys").toFile(), "0.0.0.0:0", receipt.bootstrap, pins, loopback,
        )
        val signals = PlatformSignals(flowOf(true), emptyFlow())
        core = AlwaysOnCore(scope, bindings, root.store.toFile(), library, signals, network)
        val node = core.startJoined()
        val writer = JoinedWriter(joinedRuntime(packageDir), { root.owned }, { node.isRunning }, receipt.current) {
            val environment = root.environment() + bindings.profileLaunchEnvironment()
            launch(environment + ("LETTA_LOCAL_BACKEND_DIR" to root.backend.toString()), registry)
        }
        session = JoinedSession(writer)
        session.bindPlacements(registry, receipt.self)
        core.connectMember(peer, null)
        watches += scope.launch {
            node.membershipViews().collect { view ->
                if (view.members.none { it.nodeId == receipt.self && it.status == MemberStatus.ACTIVE }) session.close()
                else session.membershipChanged()
            }
        }
        watches += scope.launch {
            node.localPlacementViews().catch { }.collect { session.observe(it) }
            session.observe(null)
        }
        watches += scope.launch {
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

    fun onActive() = session.onActive()
    fun onClose() = session.onClose()
    fun snapshot() = session.snapshot()
    internal fun heldAgents() = session.heldAgents

    suspend fun close() {
        if (::session.isInitialized) session.close()
        watches.forEach { it.cancelAndJoin() }
        if (::core.isInitialized) core.shutdown()
        root.close()
    }
}
