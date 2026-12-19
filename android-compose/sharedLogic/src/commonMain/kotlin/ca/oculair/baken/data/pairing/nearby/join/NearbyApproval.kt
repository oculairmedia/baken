package ca.oculair.baken.data.pairing.nearby.join

import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinAdminWire
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.jvm.JvmInline

/** What a confirmed join gave the new device, as the host applied it; [agentIds] null means every agent it may use. */
data class JoinGrant(val capabilities: Set<String> = emptySet(), val agentIds: Set<String>? = null)

/** An opaque nearby-join request identifier. */
@JvmInline
value class NearbyApprovalId private constructor(val value: String) {
    companion object {
        fun parse(value: String): NearbyApprovalId? = value.takeIf { it.isNotBlank() }?.let(::NearbyApprovalId)
    }
}

/** An unclaimed nearby request that a person may choose to review. */
data class NearbyApprovalRequest(
    val id: NearbyApprovalId,
    val requester: JoinNodeId,
    val name: String,
    val access: JoinAccess,
)

/** The claimed request that requires an explicit human comparison and decision. */
data class NearbyApprovalClaim(
    val id: NearbyApprovalId,
    val requester: JoinNodeId,
    val name: String,
    val access: JoinAccess,
    val comparisonCode: ComparisonCode,
    /** The host's nonce for this claim. Confirm and cancel echo it so a decision binds to this one approval. */
    val hostNonce: HostNonce,
    /** How long the host still waits for a decision, in seconds by its own clock when it was claimed; 0: not said. */
    val expiresInSec: Long = 0L,
)

sealed interface NearbyApprovalState {
    data object Idle : NearbyApprovalState
    data object Loading : NearbyApprovalState
    data class Requests(val requests: List<NearbyApprovalRequest>) : NearbyApprovalState
    data class Comparing(val claim: NearbyApprovalClaim) : NearbyApprovalState
    /** [name] was admitted with [grant], as the host reports it. */
    data class Confirmed(val name: String, val grant: JoinGrant = JoinGrant()) : NearbyApprovalState

    /**
     * The host admitted [name] but did not apply the picked agents (it predates picking them): this approval is not
     * reported as done, and the person is told the Baken needs an update to pick agents.
     */
    data class PickNotApplied(val name: String) : NearbyApprovalState
    data class Rejected(val name: String) : NearbyApprovalState
    data class Error(val message: String) : NearbyApprovalState
}

/**
 * Reviews incoming nearby join requests over authenticated admin RPC. It only reads after an explicit
 * load action, and never confirms a claim until the person compares the displayed code and approves.
 */
class NearbyApproval(private val rpc: suspend (method: String, params: JsonObject) -> JsonElement?) {
    private val _state = MutableStateFlow<NearbyApprovalState>(NearbyApprovalState.Idle)
    val state: StateFlow<NearbyApprovalState> = _state.asStateFlow()

    suspend fun load() {
        _state.value = NearbyApprovalState.Loading
        apply(runCatching {
            val result = call(NearbyJoinAdminWire.REQUESTS, EMPTY_PARAMS)
            val requests = result[NearbyJoinAdminWire.REQUESTS_KEY]?.jsonArray.orEmpty()
                .mapNotNull(::requestOf)
                .filterNot { it.claimed }
                .map { NearbyApprovalRequest(it.id, it.requester, it.name, it.access) }
            NearbyApprovalState.Requests(requests)
        })
    }

    suspend fun claim(id: NearbyApprovalId) {
        val request = (_state.value as? NearbyApprovalState.Requests)?.requests?.firstOrNull { it.id == id } ?: return
        _state.value = NearbyApprovalState.Loading
        apply(runCatching {
            val claimed = claimOf(call(NearbyJoinAdminWire.CLAIM, requestIdParams(id)))
                ?: error(INVALID_REQUEST)
            check(claimed.id == id && claimed.requester == request.requester) { DIFFERENT_REQUEST }
            NearbyApprovalState.Comparing(claimed)
        })
    }

    /**
     * Confirms the claim the person compared. [access] is what the approving device chose for the new one (null keeps
     * what it asked for) and [agentIds] the agents it picked (null: all it may use itself); the host applies both in
     * the one admission, capped at the approver's own, and echoes the agents it applied. Nothing narrows a device after
     * admission, so a pick the host does not echo is never shown as confirmed: [NearbyApprovalState.PickNotApplied]
     * (the approver's Baken needs an update to pick agents).
     */
    suspend fun approve(access: JoinAccess? = null, agentIds: Set<String>? = null) {
        val claim = (_state.value as? NearbyApprovalState.Comparing)?.claim ?: return
        _state.value = NearbyApprovalState.Loading
        apply(runCatching {
            val result = call(JoinAdminWire.CONFIRM, decisionParams(claim, access, agentIds))
            check(result.text(JoinAdminWire.NODE_ID) == claim.requester.hex) { CONFIRM_FAILED }
            val picked = agentIds?.takeIf { it.isNotEmpty() }
            when {
                picked == null -> NearbyApprovalState.Confirmed(claim.name, result.grant())
                result.appliedAgents()?.let(picked::containsAll) == true -> NearbyApprovalState.Confirmed(claim.name, result.grant())
                else -> NearbyApprovalState.PickNotApplied(claim.name)
            }
        })
    }

    private fun JsonObject.appliedAgents(): Set<String>? =
        (get(JoinAdminWire.AGENT_IDS) as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()

    private fun JsonObject.grant(): JoinGrant = JoinGrant(
        capabilities = (get(JoinAdminWire.CAPABILITIES) as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
        agentIds = appliedAgents(),
    )

    /** Rejects a claimed request; a cancel failure remains visible because rejection was not confirmed. */
    suspend fun reject() {
        val claim = (_state.value as? NearbyApprovalState.Comparing)?.claim ?: return
        _state.value = NearbyApprovalState.Loading
        apply(runCatching {
            val result = call(JoinAdminWire.CANCEL, decisionParams(claim))
            check(result[JoinAdminWire.CANCELLED]?.jsonPrimitive?.contentOrNull == "true") { CANCEL_FAILED }
            NearbyApprovalState.Rejected(claim.name)
        })
    }

    fun dismiss() {
        _state.value = NearbyApprovalState.Idle
    }

    private fun apply(outcome: Result<NearbyApprovalState>) {
        _state.value = outcome.getOrElse { failure ->
            if (failure is CancellationException) throw failure
            NearbyApprovalState.Error(USER_SAFE_ERROR)
        }
    }

    private suspend fun call(method: String, params: JsonObject): JsonObject =
        rpc(method, params) as? JsonObject ?: error("$method returned no result")

    private fun requestOf(element: JsonElement): ListedRequest? {
        val value = element as? JsonObject ?: return null
        return listedRequest(
            id = NearbyApprovalId.parse(value.text(NearbyJoinAdminWire.REQUEST_ID)),
            requester = JoinNodeId.parse(value.text(NearbyJoinAdminWire.REQUESTER_NODE_ID)),
            access = JoinAccess.of(value.text(NearbyJoinAdminWire.REQUESTED_ACCESS)),
            name = value.text(NearbyJoinAdminWire.NAME),
            claimed = value[NearbyJoinAdminWire.CLAIMED]?.jsonPrimitive?.contentOrNull == "true",
        )
    }

    private fun listedRequest(
        id: NearbyApprovalId?,
        requester: JoinNodeId?,
        access: JoinAccess?,
        name: String,
        claimed: Boolean,
    ): ListedRequest? = if (id == null || requester == null || access == null) null else ListedRequest(
        id = id,
        requester = requester,
        name = name.ifBlank { "Nearby device" },
        access = access,
        claimed = claimed,
    )

    private fun claimOf(value: JsonObject): NearbyApprovalClaim? = runCatching {
        val id = NearbyApprovalId.parse(value.text(NearbyJoinAdminWire.REQUEST_ID)) ?: error(INVALID_REQUEST)
        val host = JoinNodeId.parse(value.text(NearbyJoinAdminWire.HOST_NODE_ID)) ?: error(INVALID_REQUEST)
        val requester = JoinNodeId.parse(value.text(NearbyJoinAdminWire.REQUESTER_NODE_ID)) ?: error(INVALID_REQUEST)
        val requesterNonce = JoinNonce.parse(value.text(NearbyJoinAdminWire.REQUESTER_NONCE)) ?: error(INVALID_REQUEST)
        val hostNonce = HostNonce.parse(value.text(NearbyJoinAdminWire.HOST_NONCE)) ?: error(INVALID_REQUEST)
        val access = JoinAccess.of(value.text(NearbyJoinAdminWire.REQUESTED_ACCESS)) ?: error(INVALID_REQUEST)
        val request = JoinRequest(
            requester,
            value.text(NearbyJoinAdminWire.NAME).ifBlank { "Nearby device" },
            requesterNonce,
            value.long(CREATED_AT_SEC),
        )
        NearbyApprovalClaim(
            id,
            requester,
            request.displayName,
            access,
            ComparisonCode.of(host, request, hostNonce),
            hostNonce,
            value.long(NearbyJoinAdminWire.EXPIRES_IN_SEC),
        )
    }.getOrNull()

    private fun JsonObject.text(key: String): String = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String): Long = text(key).toLongOrNull() ?: 0L

    private data class ListedRequest(
        val id: NearbyApprovalId,
        val requester: JoinNodeId,
        val name: String,
        val access: JoinAccess,
        val claimed: Boolean,
    )

    private companion object {
        const val CREATED_AT_SEC = "createdAtSec"
        const val INVALID_REQUEST = "invalid request"
        const val DIFFERENT_REQUEST = "different request"
        const val CONFIRM_FAILED = "confirm failed"
        const val CANCEL_FAILED = "cancel failed"
        const val USER_SAFE_ERROR = "Nearby approval is unavailable. Try again."
        val EMPTY_PARAMS = buildJsonObject { }
        fun requestIdParams(id: NearbyApprovalId) = buildJsonObject {
            put(NearbyJoinAdminWire.REQUEST_ID, id.value)
        }

        fun decisionParams(claim: NearbyApprovalClaim, access: JoinAccess? = null, agentIds: Set<String>? = null) =
            buildJsonObject {
                put(NearbyJoinAdminWire.REQUEST_ID, claim.id.value)
                put(NearbyJoinAdminWire.HOST_NONCE, claim.hostNonce.text)
                access?.let { put(JoinAdminWire.ACCESS, it.wire) }
                agentIds?.takeIf { it.isNotEmpty() }?.let { put(JoinAdminWire.AGENT_IDS, JsonArray(it.sorted().map(::JsonPrimitive))) }
            }
    }
}
