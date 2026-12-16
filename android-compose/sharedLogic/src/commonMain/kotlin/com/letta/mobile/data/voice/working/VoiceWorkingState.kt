package com.letta.mobile.data.voice.working

import com.letta.mobile.data.model.ConversationId

/**
 * Host-owned bookkeeping for delegated voice requests. It is intentionally independent of transport,
 * activation, and presentation. The reducer reports a newly speakable result as a transition effect.
 */
data class VoiceWorkingState(
    val calls: Map<VoiceCallScope, VoiceWorkingCall> = emptyMap(),
)

/** A live call is scoped by conversation and opaque call identity. */
data class VoiceCallScope(
    val conversationId: ConversationId,
    val callId: VoiceCallId,
)

@JvmInline
value class VoiceCallId(val value: String)

@JvmInline
value class VoiceRequestId(val value: String)

data class VoiceWorkingCall(
    val requests: Map<VoiceRequestId, VoiceWorkingRequest> = emptyMap(),
)

data class VoiceWorkingRequest(
    val text: String,
    val superseded: Boolean = false,
    val delivered: Boolean = false,
    val result: String? = null,
)

data class VoiceWorkingResult(
    val scope: VoiceCallScope,
    val requestId: VoiceRequestId,
    val text: String,
)

sealed interface VoiceWorkingEvent {
    /** A host-owned lookup began for [requestId]. Duplicate starts retain the original request. */
    data class Started(
        val scope: VoiceCallScope,
        val requestId: VoiceRequestId,
        val text: String,
    ) : VoiceWorkingEvent

    /** A final user correction supersedes this outstanding request only. */
    data class ExplicitCorrection(
        val scope: VoiceCallScope,
        val requestId: VoiceRequestId,
    ) : VoiceWorkingEvent

    /** A result is retained once; an unsuperseded result produces one speech effect. */
    data class Result(
        val scope: VoiceCallScope,
        val requestId: VoiceRequestId,
        val text: String,
    ) : VoiceWorkingEvent

    /** The call ended; its bounded host-owned state is discarded. */
    data class Teardown(
        val scope: VoiceCallScope,
    ) : VoiceWorkingEvent
}

data class VoiceWorkingTransition(
    val state: VoiceWorkingState,
    val speech: VoiceWorkingResult? = null,
)

/** Pure transition table for host-owned live voice delegation state. */
object VoiceWorkingStateReducer {
    const val MAX_CALLS = 16
    const val MAX_REQUESTS_PER_CALL = 32

    fun reduce(state: VoiceWorkingState, event: VoiceWorkingEvent): VoiceWorkingTransition = when (event) {
        is VoiceWorkingEvent.Started -> state.start(event)
        is VoiceWorkingEvent.ExplicitCorrection -> VoiceWorkingTransition(state.correct(event))
        is VoiceWorkingEvent.Result -> state.result(event)
        is VoiceWorkingEvent.Teardown -> VoiceWorkingTransition(state.copy(calls = state.calls - event.scope))
    }

    private fun VoiceWorkingState.start(event: VoiceWorkingEvent.Started): VoiceWorkingTransition {
        val existing = calls[event.scope]
        if (existing != null && event.requestId in existing.requests) return VoiceWorkingTransition(this)
        if (existing == null && calls.size >= MAX_CALLS) return VoiceWorkingTransition(this)
        if (existing != null && existing.requests.size >= MAX_REQUESTS_PER_CALL) return VoiceWorkingTransition(this)
        val call = existing ?: VoiceWorkingCall()
        val next = copy(calls = calls + (event.scope to call.copy(
            requests = call.requests + (event.requestId to VoiceWorkingRequest(event.text)),
        )))
        return VoiceWorkingTransition(next)
    }

    private fun VoiceWorkingState.correct(event: VoiceWorkingEvent.ExplicitCorrection): VoiceWorkingState {
        val call = calls[event.scope] ?: return this
        val request = call.requests[event.requestId] ?: return this
        if (request.delivered || request.superseded) return this
        val corrected = request.copy(superseded = true)
        return copy(calls = calls + (event.scope to call.copy(
            requests = call.requests + (event.requestId to corrected),
        )))
    }

    private fun VoiceWorkingState.result(event: VoiceWorkingEvent.Result): VoiceWorkingTransition {
        val call = calls[event.scope] ?: return VoiceWorkingTransition(this)
        val request = call.requests[event.requestId] ?: return VoiceWorkingTransition(this)
        if (request.delivered) return VoiceWorkingTransition(this)
        val delivered = request.copy(delivered = true, result = event.text)
        val next = copy(calls = calls + (event.scope to call.copy(
            requests = call.requests + (event.requestId to delivered),
        )))
        val speech = if (delivered.superseded) null else VoiceWorkingResult(event.scope, event.requestId, event.text)
        return VoiceWorkingTransition(next, speech)
    }
}
