package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.HostVoiceQuestions
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.LiveDelegationGate
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.backend.legacy.FakeBackendCall
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.TelemetryRecorder
import com.letta.mobile.util.TelemetryValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The host's own delegation in a live call (contract section 7, host-originated delegation): Jev judges each final user line in
 * the background; a line that needs a lookup or the agent, and that the model did not delegate itself within the grace window, is
 * delegated by the host through the same delegation path, once, and its result reaches the plugin as a `host_` `tool.result`.
 */
class BackendCallRelayJevGateTest {
    private val out = mutableListOf<String>()
    private val backend = FakeBackendCall()
    private val requests = mutableListOf<String>()
    private val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId("a"), ConversationId("c"), "amphionlive")

    /**
     * Jev as the host's seam sees it: scores per utterance for exactly the questions asked; an utterance it has no score for, or a
     * question outside the live gate's two, is a missing answer, which production reads as [VoiceJudgement.Unavailable].
     */
    private class FakeJev(
        private val scores: Map<String, Pair<Double, Double>>,
        private val latencyMs: Long = 0,
        private val down: Boolean = false,
    ) : VoiceDecisionModel {
        val asked = mutableListOf<VoiceJudgementRequest>()

        override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
            check(request.questions.isNotEmpty()) { "production answers an empty question list without asking" }
            asked += request
            delay(latencyMs)
            if (down) return VoiceJudgement.Unavailable
            val (lookup, agent) = scores[request.utterance.value] ?: return VoiceJudgement.Unavailable
            val known = mapOf(HostVoiceQuestions.NEEDS_LOOKUP.id to lookup, HostVoiceQuestions.NEEDS_AGENT.id to agent)
            if (request.questions.any { it.id !in known }) return VoiceJudgement.Unavailable
            return VoiceJudgement.Answered(request.questions.associate { it.id to VoiceProbability(known.getValue(it.id)) })
        }
    }

    private val turns = VoiceTurns { _, _, _, request ->
        requests += request
        flow {
            delay(AGENT_MS)
            emit(VoiceReply.Text("Jazz festival downtown."))
            emit(VoiceReply.Finished(false))
        }
    }

    private fun TestScope.relay(jev: VoiceDecisionModel, mayRead: () -> Boolean = { true }) = BackendCallRelay(
        backend, target, backgroundScope, turns, { out += it }, { true },
        LiveLineJudge(jev, VoiceAgentId("a"), "call-1", mayRead, testScheduler.timeSource),
    )

    private fun final(item: String, text: String) =
        BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 1, itemId = item, text = text)

    private fun started(item: String) = BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = item)

    private fun toolCall(id: String, request: String) = BackendEvent(
        type = BackendEventType.TOOL_CALL, tMs = 1, callId = id, name = "delegate_to_chat",
        arguments = JsonObject(mapOf("request" to JsonPrimitive(request))),
    )

    private fun replyStarted(item: String) =
        BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 2, responseId = "r-$item", itemId = item)

    private fun replyDone(item: String, text: String) = BackendEvent(
        type = BackendEventType.REPLY_DONE, tMs = 3, responseId = "r-$item", itemId = item,
        status = com.letta.mobile.data.voice.host.v2.live.ResponseStatus.COMPLETED,
        audioSamples = com.letta.mobile.data.voice.host.v2.base.CallSample(0), text = text,
    )

    private fun TestScope.settle() {
        advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + AGENT_MS + 1)
        runCurrent()
    }

    @Test
    fun aLookupLineTheModelDidNotDelegateIsDelegatedOnceByTheHostAndAnsweredAsAHostToolResult() = runTest {
        val relay = relay(FakeJev(mapOf(TORONTO to (0.9 to 0.2))))
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        settle()
        assertEquals(listOf(TORONTO), requests, "one delegation, the line itself as the request (no earlier turns)")
        val result = backend.sent.single()
        assertEquals(BackendEventType.TOOL_RESULT, result.type)
        assertEquals("host_1", result.callId)
        assertEquals("item-u1", result.inReplyTo)
        assertEquals("Jazz festival downtown.", result.text)
        // The frame is the contract's host-originated shape (section 7).
        val frame = BackendFixtures.encode(result) as JsonObject
        assertEquals(setOf("type", "call_id", "text", "in_reply_to"), frame.keys)
        assertEquals(listOf(LiveEventType.ITEM_CREATED, LiveEventType.ITEM_DONE), out.mapNotNull { LiveVoiceBridge.decode(it)?.type }
            .filter { it == LiveEventType.ITEM_CREATED || it == LiveEventType.ITEM_DONE }.takeLast(2))
    }

    @Test
    fun whenTheModelAlsoDelegatesTheLineWithinTheGraceWindowThereIsExactlyOneDelegationTheModels() = runTest {
        val relay = relay(FakeJev(mapOf(TORONTO to (0.9 to 0.2))))
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        advanceTimeBy(500)
        relay.fromBackend(toolCall("delegate_1", "What's on in Toronto this weekend?"))
        settle()
        assertEquals(listOf("What's on in Toronto this weekend?"), requests)
        val result = backend.sent.single()
        assertEquals("delegate_1", result.callId)
        assertNull(result.inReplyTo, "an answer to the model's own call is the plain tool.result")
    }

    @Test
    fun whenTheModelDelegatesALineTheHostIsAlreadyDelegatingItJoinsTheHostsDelegationAndOnlyItsCallIsAnswered() = runTest {
        val relay = relay(FakeJev(mapOf(TORONTO to (0.9 to 0.2))))
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + 1)
        runCurrent()
        assertEquals(1, requests.size, "the host started its delegation after the grace window")
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        settle()
        assertEquals(1, requests.size, "the model's late call did not start a second turn")
        val result = backend.sent.single()
        assertEquals("delegate_1", result.callId)
        assertEquals("Jazz festival downtown.", result.text)
    }

    /** The host's delegation of item-u1 has started (the grace window passed with no model call). */
    private suspend fun TestScope.hostDelegating(): BackendCallRelay {
        val relay = relay(FakeJev(mapOf(TORONTO to (0.9 to 0.2))))
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + 1)
        runCurrent()
        assertEquals(1, requests.size, "the host started its delegation after the grace window")
        return relay
    }

    private fun answersByCall(): Map<String?, List<BackendEventType>> = backend.sent.groupBy({ it.callId }, { it.type })

    @Test
    fun aJoinedModelCallIdRepeatedWhileTheHostTurnRunsIsAnsweredOnceWithTheHostsResult() = runTest {
        val relay = hostDelegating()
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        settle()
        assertEquals(1, requests.size, "one agent turn")
        assertEquals(mapOf<String?, List<BackendEventType>>("delegate_1" to listOf(BackendEventType.TOOL_RESULT)), answersByCall())
        assertEquals("Jazz festival downtown.", backend.sent.single().text)
    }

    @Test
    fun aJoinedModelCallIdRepeatedAfterTheHostTurnFinishedStartsNoSecondTurnAndIsNotAnsweredAgain() = runTest {
        val relay = hostDelegating()
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        settle()
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        settle()
        assertEquals(1, requests.size, "one agent turn")
        assertEquals(mapOf<String?, List<BackendEventType>>("delegate_1" to listOf(BackendEventType.TOOL_RESULT)), answersByCall())
    }

    @Test
    fun aSecondDistinctModelCallOnAJoinedLineSharesTheHostsResultWhileRunningAndAfterItFinished() = runTest {
        val relay = hostDelegating()
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        relay.fromBackend(toolCall("delegate_2", "toronto events again"))
        settle()
        relay.fromBackend(toolCall("delegate_3", "and once more"))
        relay.fromBackend(toolCall("delegate_2", "toronto events again"))
        settle()
        assertEquals(1, requests.size, "one agent turn")
        val result = listOf(BackendEventType.TOOL_RESULT)
        assertEquals(
            mapOf<String?, List<BackendEventType>>("delegate_1" to result, "delegate_2" to result, "delegate_3" to result),
            answersByCall(),
        )
        assertTrue(backend.sent.all { it.text == "Jazz festival downtown." && it.inReplyTo == null })
    }

    @Test
    fun aHostDelegationStillPendingWhenItsLineIsEvictedIsStillDelivered() = runTest {
        val relay = hostDelegating()
        repeat(EVICTING_LINES) { relay.fromBackend(started("item-n$it")) }
        settle()
        val result = backend.sent.single()
        assertEquals("host_1", result.callId)
        assertEquals("item-u1", result.inReplyTo)
        assertEquals("Jazz festival downtown.", result.text)
    }

    @Test
    fun aModelCallJoinedToAHostDelegationWhoseLineIsEvictedIsStillAnswered() = runTest {
        val relay = hostDelegating()
        relay.fromBackend(toolCall("delegate_1", "toronto events"))
        repeat(EVICTING_LINES) { relay.fromBackend(started("item-n$it")) }
        settle()
        assertEquals(1, requests.size)
        assertEquals(mapOf<String?, List<BackendEventType>>("delegate_1" to listOf(BackendEventType.TOOL_RESULT)), answersByCall())
    }

    @Test
    fun backchannelsJevSaysNeedNothingAreNeverDelegated() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val relay = relay(FakeJev(mapOf("mm-hm" to (0.05 to 0.1), "okay" to (0.1 to 0.2))))
            relay.fromBackend(started("item-u1"))
            relay.fromBackend(final("item-u1", "mm-hm"))
            relay.fromBackend(started("item-u2"))
            relay.fromBackend(final("item-u2", "okay"))
            settle()
        }
        assertTrue(requests.isEmpty())
        assertTrue(backend.sent.isEmpty())
        val gate = recorder.snapshot().filter { it.name == LiveLineJudge.EVENT }
        assertEquals(listOf("pass", "pass"), gate.map { (it.attrs.getValue("outcome") as TelemetryValue.Text).value })
        val scores = gate.reversed().map { it.attrs.getValue("needsLookup") to it.attrs.getValue("needsAgent") }
        assertEquals(
            listOf(TelemetryValue.Numeric(0.05) to TelemetryValue.Numeric(0.1), TelemetryValue.Numeric(0.1) to TelemetryValue.Numeric(0.2)),
            scores,
        )
        assertTrue(gate.all { it.attrs["latencyMs"] is TelemetryValue.Numeric }, "every judgement records its latency")
        val logged = recorder.snapshot().joinToString { it.toLine() }
        assertTrue("mm-hm" !in logged && "okay" !in logged, "no words in telemetry")
    }

    @Test
    fun aReferenceIsResolvedTheRequestCarriesThePrecedingTorontoTurns() = runTest {
        val jev = FakeJev(mapOf(TORONTO to (0.2 to 0.1), VANCOUVER to (0.9 to 0.3)))
        val relay = relay(jev)
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        relay.fromBackend(replyStarted("item-a1"))
        relay.fromBackend(replyDone("item-a1", "There's a jazz festival at Nathan Phillips Square."))
        relay.fromBackend(started("item-u2"))
        relay.fromBackend(final("item-u2", VANCOUVER))
        settle()
        val request = requests.single()
        assertTrue(request.endsWith(VANCOUVER), request)
        assertTrue("Toronto" in request && "jazz festival" in request, request)
        assertEquals("item-u2", backend.sent.single().inReplyTo)
        assertTrue(jev.asked.last().context!!.value.contains("Toronto"), "Jev judges the line with the turns before it")
    }

    @Test
    fun aJevThatIsDownOrSlowDelegatesNothingAndNeverHoldsUpTheVoicesReply() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val slow = relay(FakeJev(mapOf(TORONTO to (0.95 to 0.9)), latencyMs = 10_000))
            slow.fromBackend(started("item-u1"))
            slow.fromBackend(final("item-u1", TORONTO))
            slow.fromBackend(replyStarted("item-a1"))
            // The reply reached the device at once, while Jev was still thinking.
            assertTrue(out.any { LiveVoiceBridge.decode(it)?.type == LiveEventType.RESPONSE_CREATED })
            advanceTimeBy(12_000)
            runCurrent()
            val down = relay(FakeJev(emptyMap(), down = true))
            down.fromBackend(started("item-u9"))
            down.fromBackend(final("item-u9", TORONTO))
            settle()
        }
        assertTrue(requests.isEmpty())
        assertTrue(backend.sent.isEmpty())
        val gate = recorder.snapshot().filter { it.name == LiveLineJudge.EVENT }.reversed()
        assertEquals(listOf("timeout", "unavailable"), gate.map { (it.attrs.getValue("outcome") as TelemetryValue.Text).value })
        assertEquals(TelemetryValue.Numeric(LiveLineJudge.JUDGE_TIMEOUT_MS), gate.first().attrs.getValue("latencyMs"))
    }

    @Test
    fun aPeerThatMayNotReadTheConversationSendsJevNothing() = runTest {
        val jev = FakeJev(mapOf(TORONTO to (0.9 to 0.9)))
        val relay = relay(jev, mayRead = { false })
        relay.fromBackend(started("item-u1"))
        relay.fromBackend(final("item-u1", TORONTO))
        settle()
        assertTrue(jev.asked.isEmpty())
        assertTrue(requests.isEmpty() && backend.sent.isEmpty())
    }

    @Test
    fun aPluginCallIdInTheHostsReservedPrefixIsNotServed() = runTest {
        val relay = relay(FakeJev(emptyMap()))
        relay.fromBackend(toolCall("host_1", "x"))
        settle()
        assertTrue(requests.isEmpty() && backend.sent.isEmpty())
    }

    @Test
    fun theJudgeExistsOnlyForAPluginThatTakesHostResultsOnACallThatNamedTools() {
        val jev = FakeJev(emptyMap())
        val amphion = BackendFixtures.load("handshake-amphionlive.json").manifest()
        val personaplex: PluginManifest = BackendFixtures.load("handshake-personaplex.json").manifest()
        val read = { true }
        assertTrue(LiveLineJudge.forCall(jev, VoiceAgentId("a"), "c", read, setOf("tools"), amphion) != null)
        assertNull(LiveLineJudge.forCall(jev, VoiceAgentId("a"), "c", read, setOf("tools"), personaplex))
        assertNull(LiveLineJudge.forCall(jev, VoiceAgentId("a"), "c", read, emptySet(), amphion))
        assertNull(LiveLineJudge.forCall(jev, VoiceAgentId("a"), "c", null, setOf("tools"), amphion))
        assertNull(LiveLineJudge.forCall(null, VoiceAgentId("a"), "c", read, setOf("tools"), amphion))
    }

    private companion object {
        const val TORONTO = "what's happening in Toronto this weekend"
        const val VANCOUVER = "same with Vancouver"
        const val AGENT_MS = 3_000L

        /** More newer user lines than the gate keeps (32). */
        const val EVICTING_LINES = 40
    }
}
