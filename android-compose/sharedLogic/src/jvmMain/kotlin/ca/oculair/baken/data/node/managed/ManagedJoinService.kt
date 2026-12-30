package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.device.DeviceCarrier
import ca.oculair.baken.data.node.carrier.device.DeviceProtocol
import ca.oculair.baken.data.node.carrier.device.HOLDER_TURNS
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.turn.HolderRecordSink
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.serveDeviceJoin
import ca.oculair.baken.data.node.managed.routing.ManagedChatDispatcher
import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.data.node.managed.turn.ManagedHolderRecords
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

internal class ManagedJoinService(
    private val scope: CoroutineScope, carrier: DeviceCarrier<IrohNodeProtocolHandler>,
    private val root: java.nio.file.Path? = null,
) {
    private val placements = ca.oculair.baken.data.node.managed.turn.NoticePlacements(root)
    private val lifetime = SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job])
    @Volatile private var host: GenerationHost? = null

    private val joinLinks = ConcurrentHashMap<String, DeviceJoinChannel>()

    @Volatile private var recordReceiver: ManagedHolderRecords? = null

    val holderTurns = HolderTurns()
    val handlers = listOf(joinHandler(carrier, DEVICE_JOIN), joinHandler(carrier, DEVICE_RESUME),
        carrier.holderHandler({ authorizes(HOLDER_TURNS, it) }, ::serveHolder))

    private fun joinHandler(carrier: DeviceCarrier<IrohNodeProtocolHandler>, protocol: String) =
        carrier.joinHandler(DeviceProtocol(protocol), protocol == DEVICE_JOIN, { authorizes(protocol, it) }) {
            serveJoin(protocol, it)
        }

    private suspend fun serveHolder(link: HolderLink) {
        exchange(HOLDER_TURNS, link.peer) { generation ->
            coroutineScope {
                val records = recordReceiver?.let { launch { it.receive(link, generation) } }
                try { holderTurns.serve(link) } finally { records?.cancel() }
            }
            "OK"
        }
    }

    fun remoteInput(core: ca.oculair.baken.data.node.core.CoreNodeHandle):
        ca.oculair.baken.data.controller.node.iroh.RemoteInputDispatcher {
        val resolver = holderResolver(core, { host }, { holderTurns })
        return ManagedChatDispatcher(scope + lifetime, resolver, root = root) { peer, request, accepted, current ->
            val key = ca.oculair.baken.data.node.carrier.turn.HolderRecordKey(request.agent, request.conversation, request.epoch)
            placements.remember(peer, key)
            (holderTurns.ask(peer, request, accepted, current) as? HolderTurnResult.Refused)?.reason
        }
    }

    fun attachRecords(core: CoreNodeHandle, sink: HolderRecordSink) {
        recordReceiver = ManagedHolderRecords(core, sink, root)
    }

    fun start(generationHost: GenerationHost) {
        check(host == null && lifetime.isActive)
        host = generationHost
    }

    suspend fun shutdown() = lifetime.cancelAndJoin()

    fun devicePath(shell: String): String {
        holderTurns.selectedPath(shell)?.let { return "path=$it (messages)" }
        joinLinks[shell]?.selectedPath()?.let { return "path=$it (join)" }
        return "path=unknown"
    }

    private fun authorizes(protocol: String, shell: String) = authorizedHost(protocol, shell) != null

    private suspend fun serveJoin(protocol: String, wire: DeviceJoinChannel): String =
        exchange(protocol, wire.peer) { active ->
            val generation = if (protocol == DEVICE_JOIN) active.snapshot().generation else null
            serveDeviceJoin(wire, wire.peer, generation, deviceRights, active,
                onActive = { joinLinks[wire.peer] = wire },
                onClose = { joinLinks.remove(wire.peer, wire) },
            )
        }

    internal suspend fun exchange(
        protocol: String, shell: String, serve: suspend (GenerationHost) -> String,
    ): String {
        val active = authorizedHost(protocol, shell) ?: return "CONFLICT"
        val session = scope.async(lifetime) { serve(active) }
        return try { session.await() } finally { session.cancel() }
    }

    private fun authorizedHost(protocol: String, shell: String): GenerationHost? {
        if (!lifetime.isActive) return null
        val active = host ?: return null
        val state = active.snapshot()
        if (state.peer?.shell != shell) return null
        val permitted = when (protocol) {
            HOLDER_TURNS -> state.phase == JournalPhase.COMMITTED
            DEVICE_JOIN -> state.phase == JournalPhase.OFFERED
            DEVICE_RESUME -> state.phase in resumable
            else -> false
        }
        return active.takeIf { permitted }
    }

    private companion object {
        val resumable = setOf(JournalPhase.PAIRED, JournalPhase.PINNED, JournalPhase.ADDED, JournalPhase.COMMITTED)
    }
}
