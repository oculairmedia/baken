package com.letta.mobile.data.voice.working

import com.letta.mobile.data.model.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceWorkingStateTest {
    private val conversation = ConversationId("conversation-a")
    private val call = scope("call-a")

    @Test
    fun explicitCorrectionSupersedesOnlyItsPendingAnswerForSpeech() {
        val first = request("lookup-1")
        val second = request("lookup-2")
        val transition = reduce(
            VoiceWorkingEvent.Started(call, first, "find weather"),
            VoiceWorkingEvent.Started(call, second, "find traffic"),
            VoiceWorkingEvent.ExplicitCorrection(call, first),
            VoiceWorkingEvent.Result(call, first, "Rain later."),
            VoiceWorkingEvent.Result(call, second, "Traffic is clear."),
        )

        val requests = transition.state.calls.getValue(call).requests
        assertTrue(requests.getValue(first).superseded)
        assertEquals("Rain later.", requests.getValue(first).result)
        assertFalse(requests.getValue(second).superseded)
        assertEquals(VoiceWorkingResult(call, second, "Traffic is clear."), transition.speech)
    }

    @Test
    fun unrelatedFollowupInSameCallLeavesLookupPending() {
        val first = request("lookup-1")
        val second = request("lookup-2")
        val transition = reduce(
            VoiceWorkingEvent.Started(call, first, "find weather"),
            VoiceWorkingEvent.Started(call, second, "unrelated followup"),
            VoiceWorkingEvent.ExplicitCorrection(call, second),
        )

        val requests = transition.state.calls.getValue(call).requests
        assertFalse(requests.getValue(first).superseded)
        assertFalse(requests.getValue(first).delivered)
        assertNull(requests.getValue(first).result)
        assertTrue(requests.getValue(second).superseded)
    }

    @Test
    fun lateSupersededResultIsRetainedButSilent() {
        val id = request("lookup-1")
        val transition = reduce(
            VoiceWorkingEvent.Started(call, id, "find weather"),
            VoiceWorkingEvent.ExplicitCorrection(call, id),
            VoiceWorkingEvent.Result(call, id, "Rain later."),
        )

        assertEquals("Rain later.", transition.state.calls.getValue(call).requests.getValue(id).result)
        assertNull(transition.speech)
    }

    @Test
    fun resultEmitsSpeechOnceInCompletionOrder() {
        val first = request("lookup-1")
        val second = request("lookup-2")
        var state = VoiceWorkingState()
        state = VoiceWorkingStateReducer.reduce(state, VoiceWorkingEvent.Started(call, first, "first")).state
        state = VoiceWorkingStateReducer.reduce(state, VoiceWorkingEvent.Started(call, second, "second")).state

        val secondResult = VoiceWorkingStateReducer.reduce(state, VoiceWorkingEvent.Result(call, second, "second result"))
        val firstResult = VoiceWorkingStateReducer.reduce(secondResult.state, VoiceWorkingEvent.Result(call, first, "first result"))
        val duplicate = VoiceWorkingStateReducer.reduce(firstResult.state, VoiceWorkingEvent.Result(call, second, "changed"))
        val unrelated = VoiceWorkingStateReducer.reduce(
            firstResult.state,
            VoiceWorkingEvent.Started(scope("call-b"), request("other"), "other"),
        )

        assertEquals(VoiceWorkingResult(call, second, "second result"), secondResult.speech)
        assertEquals(VoiceWorkingResult(call, first, "first result"), firstResult.speech)
        assertNull(duplicate.speech)
        assertNull(unrelated.speech)
    }

    @Test
    fun capacityRefusesNewWorkWithoutEvictingPendingOrReplayingResults() {
        var state = VoiceWorkingState()
        repeat(VoiceWorkingStateReducer.MAX_CALLS) { index ->
            val scope = scope("call-$index")
            state = VoiceWorkingStateReducer.reduce(state, VoiceWorkingEvent.Started(scope, request("request"), "pending")).state
        }
        val refusedCall = VoiceWorkingStateReducer.reduce(
            state,
            VoiceWorkingEvent.Started(scope("overflow"), request("request"), "ignored"),
        )
        assertEquals(VoiceWorkingStateReducer.MAX_CALLS, refusedCall.state.calls.size)

        val fullCall = scope("full")
        var fullState = VoiceWorkingState()
        repeat(VoiceWorkingStateReducer.MAX_REQUESTS_PER_CALL) { index ->
            fullState = VoiceWorkingStateReducer.reduce(
                fullState,
                VoiceWorkingEvent.Started(fullCall, request("request-$index"), "pending"),
            ).state
        }
        val refusedRequest = VoiceWorkingStateReducer.reduce(
            fullState,
            VoiceWorkingEvent.Started(fullCall, request("overflow"), "ignored"),
        )
        assertEquals(VoiceWorkingStateReducer.MAX_REQUESTS_PER_CALL, refusedRequest.state.calls.getValue(fullCall).requests.size)
    }

    @Test
    fun teardownDiscardsCallAndCrossCallStateRemainsIsolated() {
        val other = scope("call-b")
        val first = request("lookup-1")
        val state = reduce(
            VoiceWorkingEvent.Started(call, first, "first"),
            VoiceWorkingEvent.Started(other, first, "second"),
            VoiceWorkingEvent.Teardown(call),
            VoiceWorkingEvent.Result(other, first, "second result"),
        ).state

        assertFalse(call in state.calls)
        assertEquals("second result", state.calls.getValue(other).requests.getValue(first).result)
    }

    private fun reduce(vararg events: VoiceWorkingEvent): VoiceWorkingTransition =
        events.fold(VoiceWorkingTransition(VoiceWorkingState())) { transition, event ->
            VoiceWorkingStateReducer.reduce(transition.state, event)
        }

    private fun scope(id: String) = VoiceCallScope(conversation, VoiceCallId(id))

    private fun request(id: String) = VoiceRequestId(id)
}
