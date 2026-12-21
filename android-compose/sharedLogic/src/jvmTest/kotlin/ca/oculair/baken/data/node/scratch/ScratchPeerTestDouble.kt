package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.RuntimePatches
import ca.oculair.baken.core.ffi.StoreFormat
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.NodeControlMethods
import ca.oculair.baken.data.node.control.remote.PairedRoute
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.appServerAdminRpcParams
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Synthetic core and in-memory replica only. Both sessions use the production paired router and controls. */
internal class ScratchPeerTestDouble(scope: CoroutineScope, role: String) : CoreNodeHandle by unusedCore() {
    private val vector = runtimeV2.getValue("pair").jsonObject.getValue(role).jsonObject
    private val endpoint = vector.text("session_endpoint_id")
    val id = CoreNodeId(vector.getValue("core_binding").jsonObject.text("core_node_id"))
    lateinit var other: ScratchPeerTestDouble
    var replica: ScratchRecord? = null
    var admin = true
    var answered = true
    var staleReplica = false
    val requests = mutableListOf<String>()
    private var status: PlacementStatus? = null
    override val isRunning = true
    override var startupProfiles = mapOf("profile/check" to "Scripted")
    override suspend fun info() = NodeInfo(
        1u, "scratch", "test", "unknown", StoreFormat(1uL, 0uL), emptyList(),
        startupProfiles.keys.toList(), RuntimePatches("unknown", null, null, null), null,
    )

    private val router = AdminRpcRouter().also { router ->
        NodeControlMethods(scope, { this }) { it == scratchAgent.value && replica != null }.install(router)
        router.register("node.info") {
            buildJsonObject {
                put("schema", 1)
                put("core_binding", vector.getValue("core_binding"))
            }
        }
    }
    private lateinit var handle: IrohConnectionHandle
    val transport = IrohChannelTransport(
        scope = scope,
        livenessProbeIntervalMs = 0L,
        testDialer = { config ->
            IrohConnectionHandle(
                config = config, ticket = "$endpoint@127.0.0.1:7777", sessionId = role,
                serverCapabilities = router.featureCapabilities, adminRpcCall = ::rpc,
                connectionAlive = { true }, close = {},
            ).also { handle = it }
        },
    )

    suspend fun connect(peer: ScratchPeerTestDouble) {
        other = peer
        transport.connect("iroh://$endpoint", "", "device", "test")
        check(requests.isEmpty())
    }

    fun route() = PairedRoute(transport, handle)

    private suspend fun rpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
        requests += method
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = "scratch-controller", pairedDevice = true,
            grantedCapabilities = setOf(if (admin) IrohPeerCapabilities.ADMIN_FULL else IrohPeerCapabilities.CHAT_READ),
        )
        val invocation = AdminRpcInvocation("probe", method, appServerAdminRpcParams(path, body), context)
        val wire = router.dispatch(invocation)
        return AppServerProtocol.decodeFrame(wire, AppServerChannel.Control).frame as AppServerInboundFrame.AdminRpcResponse
    }

    override suspend fun address() = PeerAddress(id.hex, emptyList(), null)
    override suspend fun placement(agent: AgentId): PlacementStatus? {
        check(agent == scratchAgent)
        return status
    }

    override suspend fun createAgent(agent: AgentId) {
        check(agent == scratchAgent && replica != null && status == null)
        status = PlacementStatus(agent.value, id.hex, 1u, id.hex, "active", null, "active", 1u)
    }

    override suspend fun membership(): MembershipView {
        val members = listOf(this, other).map {
            Member(it.id.hex, MemberStatus.ACTIVE, null, it.id.hex.take(8), listOf("node.execute", "store"))
        }
        return MembershipView("scratch", null, false, listOf("03".repeat(32)), members)
    }

    override fun presenceViews() = flowOf(listOf(PeerPresence(other.id.hex, true, null)))

    override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck> {
        check(placement(agent)?.gate == "active" && targets == listOf(other.id))
        return listOf(MoveCheck(other.id.hex, answered, null, emptyList()))
    }

    override suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong {
        val old = checkNotNull(placement(agent))
        check(old.gate == "active" && target == other.id)
        val next = old.epochN + 1u
        status = PlacementStatus(agent.value, target.hex, next, target.hex, "active", null, "not_holder", 1u)
        if (!staleReplica) other.status = status?.copy(gate = "active")
        other.replica = checkNotNull(replica).copy()
        return next
    }
}

internal data class ScratchRecord(
    val conversation: String = "scratch-conversation",
    val memoryTip: String = "scratch-memory",
    val history: List<String> = listOf("user:seed", "assistant:seed"),
)
