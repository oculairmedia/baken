package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.controller.node.link.NodeCallExchange
import ca.oculair.baken.data.controller.node.link.NodeConnectionWire
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject

/**
 * The node's wire as an in-process fake: control frames in on a channel, out into a list. Frames
 * arrive whole, so the carrier-side bounds have nothing to reassemble, and no call lane is ever opened.
 */
internal class FakeNodeWire(override val peerId: String) : NodeConnectionWire {
    override val localShell: Boolean = false
    val inbound = Channel<String>(Channel.UNLIMITED)
    var afterControlFrame: (suspend () -> Unit)? = null
    lateinit var connection: IrohNodeConnection
    var beforeControlWrite: (String) -> Unit = {}
    val outbound = CopyOnWriteArrayList<String>()

    override suspend fun readControl(
        maxReassembledBytes: () -> Int,
        peerFrameParts: () -> Boolean,
        onFrame: suspend (String) -> Unit,
    ) {
        for (frame in inbound) {
            onFrame(frame)
            afterControlFrame?.invoke()
        }
    }
    override suspend fun writeControl(frame: String) {
        beforeControlWrite(frame)
        outbound += frame
    }
    override suspend fun writePush(frame: String) = Unit
    override suspend fun nextCall(): NodeCallExchange? = null
    override fun onPeerCapabilities(capabilities: Set<String>) = Unit
    override fun close(code: Long, reason: String) = Unit
    override fun recordClosed() = Unit
    override fun closeAfterServe() = Unit
}

/** A controller whose turns hang until released, so a started turn stays live. */
internal class HangingTurnController(
    base: AppServerController = FakeAppServerController(),
) : AppServerController by base {
    val commands = CopyOnWriteArrayList<TurnCommand>()
    val releaseTurns = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> {
        commands += command
        val release = CompletableDeferred<Unit>()
        releaseTurns += release
        return flow { release.await() }
    }
}

/**
 * A turn host on the test's virtual scheduler (the context, not just its Job: a scope built from the
 * Job alone has no dispatcher, so turn bodies would run on Dispatchers.Default and race the
 * assertions), exactly as [IrohNodeEndpoint.startTurnHost] parents its host.
 */
internal fun TestScope.testTurnHost(
    placementRefusal: suspend (AgentId) -> JsonObject? = { null },
): NodeTurnHost {
    val context = backgroundScope.coroutineContext
    return NodeTurnHost(CoroutineScope(context + SupervisorJob(context[Job])), placementRefusal = placementRefusal)
}

/**
 * Serves a REAL [IrohNodeConnection] over a [FakeNodeWire] (the protocol code an accepted Iroh peer
 * runs, without QUIC), pre-authenticated the way the endpoint admits an allowlisted [peerId].
 */
internal fun TestScope.serveConnection(
    peerId: String,
    controller: AppServerController,
    host: NodeTurnHost,
): FakeNodeWire {
    val wire = FakeNodeWire(peerId)
    val connection = IrohNodeConnection(
        wire = wire,
        controller = controller,
        authentication = IrohConnectionAuthentication(
            authPolicy = IrohAuthPolicy.PeerAllowlist(setOf(peerId)),
            remoteEndpointId = peerId,
        ),
        turnHost = host,
    )
    wire.connection = connection
    backgroundScope.launch { connection.serve() }
    return wire
}
