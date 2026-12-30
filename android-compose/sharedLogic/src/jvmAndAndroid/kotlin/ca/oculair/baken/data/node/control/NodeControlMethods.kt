package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.controller.node.iroh.errors.AdminRpcClientError
import ca.oculair.baken.data.node.control.fetch.FetchInput
import ca.oculair.baken.data.node.control.fetch.fetch
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.node.control.profile.isValidProfileId
import ca.oculair.baken.data.node.control.teleport.TeleportProbeSessions
import ca.oculair.baken.data.node.control.teleport.TeleportTargetScope
import ca.oculair.baken.data.node.control.teleport.TeleportTargetsRequest
import ca.oculair.baken.data.node.control.teleport.TeleportTargetsResult
import ca.oculair.baken.data.node.control.teleport.discover
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.toAgentPlacement
import ca.oculair.baken.data.node.membership.ConstellationRoster
import ca.oculair.baken.data.node.membership.toRoster
import ca.oculair.baken.data.node.placement.remote.serveRemotePlacementView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

private val CORE_NODE_ID = Regex("[0-9a-f]{64}")
private val STARTUP_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

/** Host routes for unscoped admin pairings only. Resolve the running core afresh on every call. */
internal class NodeControlMethods(
    private val scope: CoroutineScope,
    private val current: () -> CoreNodeHandle?,
    // Membership proves eligibility only. No native peer probe session is available at present.
    private val probes: TeleportProbeSessions? = null,
    private val exists: suspend (String) -> Boolean,
) {
    fun install(router: AdminRpcRouter) {
        router.moveCheckCounters = ::moveCheckCounters
        router.registerScoped(IrohPeerCapabilities.NODE_PROFILES_BOUND) { params, context ->
            serve(context) { node ->
                if (params?.isEmpty() != true) adminError("invalid_params")
                val profiles = node.boundProfiles()
                requireCurrent(node, context)
                mapOf("profiles" to profiles)
            }
        }
        router.featureCapabilities += IrohPeerCapabilities.NODE_PROFILES_BOUND
        router.registerScoped(IrohPeerCapabilities.NODE_PLACEMENT_GET) { params, context ->
            serve(context) { node ->
                val id = agent(params)
                val status = node.placement(id)
                requireCurrent(node, context)
                val nodeId = node.address().nodeId
                requireCurrent(node, context)
                PlacementResponse(status?.placement(), status?.gate ?: "ungoverned", nodeId)
            }
        }
        router.registerScoped(IrohPeerCapabilities.NODE_PLACEMENT_VIEW) { params, context ->
            serveRemotePlacementView(params, context, current)
        }
        router.registerScoped(IrohPeerCapabilities.NODE_TELEPORT_TARGETS) { params, context ->
            serve(context) { node -> targets(node, decode<TeleportTargetsRequest>(params), router, context) }
        }
        router.registerScoped(IrohPeerCapabilities.NODE_MOVE_TARGETS) { params, context ->
            serve(context) { node -> moveTargets(node, agent(params), context) }
        }
        router.registerScoped(IrohPeerCapabilities.NODE_AGENT_ADOPT) { params, context ->
            serve(context) { node -> adopt(node, agent(params), context) }
        }
        router.registerScoped(IrohPeerCapabilities.NODE_AGENT_TAKEOVER) { params, context ->
            serve(context) { node -> takeOver(node, agent(params), context) }
        }
        router.featureCapabilities += IrohPeerCapabilities.NODE_AGENT_FETCH
        router.registerScoped(IrohPeerCapabilities.NODE_AGENT_FETCH) { params, context ->
            serve(context) { node -> fetch(node, decode<FetchInput>(params)) { requireCurrent(node, context) } }
        }
        router.registerScoped(IrohPeerCapabilities.NODE_AGENT_MOVE) { params, context ->
            serve(context) { node ->
                val request = decode<MoveRequest>(params)
                if (request.agentId.isBlank()) adminError("invalid_params")
                move(node, request, context)
            }
        }
    }

    private suspend fun moveCheckCounters(context: AdminRpcRequestContext): JsonObject {
        context.requireAdmin()
        val node = current()?.takeIf { it.isRunning } ?: adminError("core_off")
        val sample = try {
            node.info().endpointCounters
        } catch (_: CoreException) {
            null
        }
        requireCurrent(node, context)
        if (sample == null || !CORE_NODE_ID.matches(sample.nodeId) || !STARTUP_ID.matches(sample.startupId)) {
            adminError("core_off")
        }
        return buildJsonObject {
            putJsonObject("move_check") {
                put("core_node_id", sample.nodeId)
                put("startup_id", sample.startupId)
                put("bytes_sent", sample.bytesSent.toString())
            }
        }
    }

    private inline fun <reified T> serve(
        context: AdminRpcRequestContext,
        operation: (CoreNodeHandle) -> T,
    ): JsonElement {
        context.requireAdmin()
        val node = current()?.takeIf { it.isRunning } ?: adminError("core_off")
        return try {
            val result = operation(node)
            context.requireAdmin()
            Json.encodeToJsonElement(result)
        } catch (_: CoreException.NotRunning) {
            adminError("core_off")
        } catch (_: CoreException.Stopped) {
            adminError("core_off")
        } catch (failure: CoreException.MoveAborted) {
            context.requireAdmin()
            throw AdminRpcClientError("move_aborted", failure.reason, failure.detail, failure.refusal, failure)
        }
    }

    private fun requireCurrent(node: CoreNodeHandle, context: AdminRpcRequestContext) {
        context.requireAdmin()
        if (node !== current() || !node.isRunning) adminError("core_off")
    }

    private suspend fun targets(
        node: CoreNodeHandle,
        request: TeleportTargetsRequest,
        router: AdminRpcRouter,
        context: AdminRpcRequestContext,
    ): TeleportTargetsResult {
        if (request.agentId.isBlank() || request.conversationId.isBlank()) adminError("invalid_params")
        val conversation = request.conversationId
        if (conversation != IdFormats.DEFAULT_CONVERSATION_ID &&
            router.recordedOwnerOf(ConversationId(conversation)) != request.agentId
        ) adminError("unknown_conversation")
        requireCurrent(node, context)
        val agent = AgentId(request.agentId)
        val before = node.targetScope(agent)
        requireCurrent(node, context)
        return before.discover(request, probes) {
            requireCurrent(node, context)
            val now = node.targetScope(agent)
            requireCurrent(node, context)
            if (before != now) adminError("scope_changed")
        }
    }

    private suspend fun CoreNodeHandle.targetScope(agent: AgentId): TeleportTargetScope {
        val self = CoreNodeId(address().nodeId)
        val status = placement(agent) ?: adminError("not_holder")
        if (!status.isActiveFor(agent) || !status.isHeldBy(self)) adminError("not_holder")
        val view = membership()
        return TeleportTargetScope(view.toRoster(self), view.heads.toSet(), status.epochN, status.epochClaimant)
            .takeIf { it.valid() } ?: adminError("scope_changed")
    }

    private suspend fun adopt(
        node: CoreNodeHandle,
        id: AgentId,
        context: AdminRpcRequestContext,
    ): AdoptResponse {
        // Only the actor can distinguish a failed genesis from an already held agent.
        if (node.placement(id) == null && !exists(id.value)) adminError("unknown_agent")
        requireCurrent(node, context)
        try {
            node.createAgent(id)
        } catch (failure: CoreException.Refused) {
            if (node.placement(id) != null) adminError("already_held")
            throw failure
        }
        return AdoptResponse(node.address().nodeId, checkNotNull(node.placement(id)).epoch())
    }

    private suspend fun move(
        node: CoreNodeHandle,
        request: MoveRequest,
        context: AdminRpcRequestContext,
    ): MoveResponse {
        val id = AgentId(request.agentId)
        val target = request.targetNodeId
        when (node.placement(id)?.gate) {
            "active" -> Unit
            // NC-2 and NC-5: join the move running toward this target, whoever started it; any other target is busy.
            "moving" -> return awaitMove(target) { coreMoves.joinIfRunning(node, request) ?: adminError("busy") }
            else -> adminError("not_holder")
        }
        val active = node.membership().members.any { it.nodeId == target && it.status == MemberStatus.ACTIVE }
        if (!active || target == node.address().nodeId) adminError("unknown_target")
        requireCurrent(node, context)
        return awaitMove(target) { coreMoves.join(node, request, scope) { node.moveAgent(id, CoreNodeId(target)) } }
    }

    private suspend fun takeOver(
        node: CoreNodeHandle,
        id: AgentId,
        context: AdminRpcRequestContext,
    ): TakeoverResponse {
        requireCurrent(node, context)
        val outcome = try {
            node.takeOverAgent(id)
        } catch (failure: CoreException.Refused) {
            // A refusal the contract does not name is a host fault, never a code the caller could act on.
            if (failure.reason in TAKEOVER_REFUSALS) adminError(failure.reason) else throw failure
        }
        return TakeoverResponse(
            ControlEpoch(outcome.epochN, outcome.epochClaimant),
            outcome.uncertain.map { ControlUncertainAction(it.idempotencyKey, it.toolCallId, it.conversationId) },
        )
    }

    /**
     * node.move.targets (MT-1..MT-7): read only this core's placement, membership and presence; ask no member anything.
     * A changed epoch, holder or heads across the presence read answers `scope_changed`.
     */
    private suspend fun moveTargets(node: CoreNodeHandle, agent: AgentId, context: AdminRpcRequestContext): MoveTargetsResponse {
        val (before, _) = node.heldTargets(agent) ?: adminError("not_holder")
        requireCurrent(node, context)
        // A core that never publishes its presence must not hold the request open (MT-2).
        val peers = withTimeoutOrNull(PRESENCE_READ_TIMEOUT) { node.presenceViews().first() } ?: adminError("presence_unavailable")
        // MT-7: whatever changed after the first read, including the holder itself, is scope_changed.
        val (after, roster) = node.heldTargets(agent, peers) ?: adminError("scope_changed")
        requireCurrent(node, context)
        if (before.scopeOfRequest() != after.scopeOfRequest()) adminError("scope_changed")
        val checked = after.withChecks(node.checkOnline(agent, after))
        requireCurrent(node, context)
        return checked.toResponse(roster)
    }

    private inline fun <reified T> decode(params: JsonObject?): T = try {
        Json.decodeFromJsonElement<T>(params ?: adminError("invalid_params"))
    } catch (_: SerializationException) {
        adminError("invalid_params")
    }

    private fun agent(params: JsonObject?): AgentId =
        AgentId(decode<AgentRequest>(params).agentId.takeIf { it.isNotBlank() } ?: adminError("invalid_params"))

    private fun PlacementStatus.epoch() = ControlEpoch(epochN, epochClaimant)

    private fun PlacementStatus.placement() = ControlPlacement(
        agentId, holderNodeId, epoch(), state, retryAfterMs?.toLong(),
    )
}

/** The refusals node.agent.takeover v1 names (the core's own codes, placement-v1 P-45). */
private val TAKEOVER_REFUSALS = setOf(
    "unknown_agent", "already_holder", "no_takeover", "no_execute", "not_active", "busy", "quorum_unsupported",
)

private fun PlacementStatus.isActiveFor(agent: AgentId): Boolean =
    agentId == agent.value && gate == "active" && state == "active"

private fun PlacementStatus.isHeldBy(node: CoreNodeId): Boolean =
    holderNodeId == node.hex && epochClaimant == node.hex

/** Only expose keys both installed at startup and still bound in the runtime, never provider handles. */
private suspend fun CoreNodeHandle.boundProfiles(): List<BoundProfile> {
    val installed = startupProfiles ?: adminError("bindings_unavailable")
    val available = info().models.toSet()
    return installed.keys.intersect(available).filter { it.startsWith("profile/") }
        .map { it.removePrefix("profile/") }.filter(::isValidProfileId).sorted()
        .map { id -> BoundProfile(id, BoundProfile.label(id, installed["profile/$id"]), true) }
}

private fun AdminRpcRequestContext.requireAdmin() {
    val original = unrestrictedAdminEndpoint() ?: adminError("permission_denied")
    val refresh = refreshFromConnection ?: return
    if (refresh()?.unrestrictedAdminEndpoint() != original) adminError("permission_denied")
}

private fun AdminRpcRequestContext.unrestrictedAdminEndpoint(): String? {
    if (!authenticated || !pairedDevice) return null
    if (IrohPeerCapabilities.ADMIN_FULL !in grantedCapabilities) return null
    if (authorizedAgentIds != null || authorizedConversationIds != null) return null
    return authenticatedEndpointId?.takeIf { it.isNotBlank() }
}

/** The core's refusal of a move that never began, as node.agent.move names it (move-check-v1 NC-5). */
/** How long node.move.targets waits for the core's presence view before answering `presence_unavailable`. */
private val PRESENCE_READ_TIMEOUT = 5.seconds

private fun moveRefusal(code: String): String = code.takeIf { it in DISTINCT_REFUSALS } ?: "not_holder"

private val DISTINCT_REFUSALS = setOf("busy", "target_ineligible")

/** The node.move.targets wire answer for [this], naming each member from [roster]; `check` is null in v1 (MT-5). */
private fun MoveTargets.toResponse(roster: ConstellationRoster): MoveTargetsResponse {
    val names = roster.members.associate { it.id to it.name }
    val rows = online.map { (node, isOnline) ->
        val check = checks[node]?.let { MoveTargetCheck(it.reason, it.detail) }
        MoveTargetRow(node.hex, names[node], isOnline, check)
    }
    return MoveTargetsResponse(ControlEpoch(epochN.toULong(), epochClaimant), heads.sorted(), rows)
}

/** The holder's move targets for [agent] with the roster they name members from; null when this node is not its holder (MT-1). */
private suspend fun CoreNodeHandle.heldTargets(
    agent: AgentId,
    peers: List<PeerPresence> = emptyList(),
): Pair<MoveTargets, ConstellationRoster>? {
    val self = CoreNodeId(address().nodeId)
    val status = placement(agent)?.takeIf { it.isActiveFor(agent) && it.isHeldBy(self) } ?: return null
    val view = membership()
    val roster = view.toRoster(self, peers)
    return MoveTargets.of(roster, view.heads, status.toAgentPlacement())?.let { it to roster }
}

/** The answer once [move] returns the opened epoch; a core refusal is its node.agent.move code (NC-5). */
private suspend fun awaitMove(target: String, move: suspend () -> ULong): MoveResponse {
    val epoch = try {
        move()
    } catch (refused: CoreException.Refused) {
        adminError(moveRefusal(refused.reason))
    } catch (refused: MoveRefusedException) {
        adminError(moveRefusal(refused.code))
    }
    return MoveResponse(ControlEpoch(epoch, target))
}
