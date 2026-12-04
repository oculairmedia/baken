package com.letta.mobile.data.pairing.join.machine

import com.letta.mobile.data.pairing.join.HostNonce
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.JoinAdminWire
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinRefusalCode
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The approving device's side of a browser sign-in, over the host's pair.join.* routes ([rpc] is this
 * device's admin_rpc to its host: method and params in, the result out, a refusal thrown). [submit] reads the scanned or pasted QR and asks the host to welcome the
 * browser; once the host is pending, both screens show the same code and [approve] signs the browser in.
 * The rules live in [PhoneApproveMachine]; this class only runs the calls it asks for.
 */
class JoinApproval(
    private val rpc: suspend (method: String, params: JsonObject) -> JsonElement?,
    private val nowSec: () -> Long,
) {
    private val _state = MutableStateFlow<PhoneApproveState?>(null)

    /** Null until a code is submitted; [reset] returns to null. */
    val state: StateFlow<PhoneApproveState?> = _state.asStateFlow()

    suspend fun submit(raw: String) {
        val scanned = PhoneApproveMachine.start(raw, nowSec())
        _state.value = scanned
        if (scanned !is PhoneApproveState.Scanned) return
        apply(
            runCatching {
                val result = call(JoinAdminWire.ADMIT, buildJsonObject { put(JoinAdminWire.LINK, raw.trim()) })
                val host = JoinNodeId.parse(result.text(JoinAdminWire.HOST_NODE_ID))
                val hostNonce = HostNonce.parse(result.text(JoinAdminWire.HOST_NONCE))
                val pendingId = result.text(JoinAdminWire.PENDING_ID)
                if (host == null || hostNonce == null || pendingId.isEmpty()) {
                    PhoneApproveEvent.HostFailed(ApproveFailure.HOST_ERROR)
                } else {
                    PhoneApproveEvent.HostPending(host, hostNonce, pendingId)
                }
            },
        )
    }

    suspend fun approve(access: JoinAccess) {
        val confirming = _state.value as? PhoneApproveState.Confirming ?: return
        _state.value = PhoneApproveMachine.next(confirming, PhoneApproveEvent.Approve)
        apply(
            runCatching {
                call(
                    JoinAdminWire.CONFIRM,
                    buildJsonObject {
                        put(JoinAdminWire.PENDING_ID, confirming.pendingId)
                        put(JoinAdminWire.ACCESS, access.wire)
                    },
                )
                PhoneApproveEvent.HostAdmitted
            },
        )
    }

    /** Stops the sign-in; when the host is already pending it also tells the browser no. */
    suspend fun cancel() {
        val pendingId = (_state.value as? PhoneApproveState.Confirming)?.pendingId
        _state.value = _state.value?.let { PhoneApproveMachine.next(it, PhoneApproveEvent.Cancel) }
        if (pendingId != null) {
            runCatching { call(JoinAdminWire.CANCEL, buildJsonObject { put(JoinAdminWire.PENDING_ID, pendingId) }) }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    /** Lets a code that sat too long expire on screen. */
    fun tick() {
        _state.value = _state.value?.let { PhoneApproveMachine.next(it, PhoneApproveEvent.Tick(nowSec())) }
    }

    fun reset() {
        _state.value = null
    }

    private fun apply(outcome: Result<PhoneApproveEvent>) {
        val event = outcome.getOrElse { failure ->
            if (failure is CancellationException) throw failure
            PhoneApproveEvent.HostFailed(failureOf(failure))
        }
        _state.value = _state.value?.let { PhoneApproveMachine.next(it, event) }
    }

    private suspend fun call(method: String, params: JsonObject): JsonObject =
        rpc(method, params) as? JsonObject ?: error("$method returned no result")

    private fun JsonObject.text(key: String): String = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()

    companion object {
        /** True when [raw] is a browser sign-in code rather than a pairing invite. */
        fun isJoinCode(raw: String): Boolean = JoinRequestCodec.isJoinCode(raw)

        /** The approver's failure for a host refusal; an authorization denial means this device lacks the right. */
        fun failureOf(failure: Throwable): ApproveFailure {
            val message = failure.message
            return when (JoinRefusalCode.of(message)) {
                JoinRefusalCode.NOT_A_JOIN_CODE -> ApproveFailure.NOT_A_JOIN_CODE
                JoinRefusalCode.EXPIRED -> ApproveFailure.EXPIRED
                JoinRefusalCode.CLOCK_WRONG -> ApproveFailure.CLOCK_WRONG
                JoinRefusalCode.UNREACHABLE -> ApproveFailure.BROWSER_UNREACHABLE
                JoinRefusalCode.NOT_ALLOWED -> ApproveFailure.NOT_ALLOWED
                JoinRefusalCode.REFUSED_BY_BROWSER -> ApproveFailure.REFUSED_BY_BROWSER
                null -> if (message?.contains(FORBIDDEN) == true) ApproveFailure.NOT_ALLOWED else ApproveFailure.HOST_ERROR
                else -> ApproveFailure.HOST_ERROR
            }
        }

        private const val FORBIDDEN = "forbidden"
    }
}
