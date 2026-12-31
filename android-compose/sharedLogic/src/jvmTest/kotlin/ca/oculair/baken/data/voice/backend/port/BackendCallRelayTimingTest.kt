package ca.oculair.baken.data.voice.backend.port

import ca.oculair.baken.data.timeline.stripEnvelopeReminders
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.HostVoiceQuestions
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveDelegationGate
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.legacy.FakeBackendCall
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.LiveEventType
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import ca.oculair.baken.util.TelemetryValue
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * The host-side latency stamps of one relayed call: the plugin's clock anchored to the host's at the first stamped plugin
 * event, and a delegated line timed from its `checking` row to the row that ends it. Nothing changes in what the device or
 * the plugin is sent; only the `live.clock` and `live.delegation` telemetry appears.
 */
class BackendCallRelayTimingTest {
    private val out = mutableListOf<String>()
    private val backend = FakeBackendCall()
    private val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId("a"), ConversationId("c"), "amphionlive")

    /** Jev as the host's seam sees it: one scored utterance, so exactly the lines the test asks about are delegated. */
    private class FakeJev(private val delegates: Boolean) : VoiceDecisionModel {
        override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement {
            check(request.questions.isNotEmpty()) { "production answers an empty question list without asking" }
            if (!delegates) return VoiceJudgement.Unavailable
            val known = mapOf(
                HostVoiceQuestions.NEEDS_LOOKUP.id to 0.9,
                HostVoiceQuestions.NEEDS_AGENT.id to 0.2,
            )
            check(request.questions.all { it.id in known })
            return VoiceJudgement.Answered(request.questions.associate { it.id to VoiceProbability(known.getValue(it.id)) })
        }
    }

    private val turns = VoiceTurns { _, _, _, request ->
        flow {
            delay(AGENT_MS)
            emit(VoiceReply.Text("Jazz festival downtown."))
            emit(VoiceReply.Finished(false))
        }.also { asked += request }
    }
    private val asked = mutableListOf<String>()

    private fun TestScope.relay(
        turns: VoiceTurns? = this@BackendCallRelayTimingTest.turns,
        judge: LiveLineJudge? = null,
    ) = BackendCallRelay(
        backend, target, backgroundScope, turns, { out += it }, { true }, judge,
    ) { testScheduler.currentTime }

    private fun sessionReady(at: Long) = BackendEvent(type = BackendEventType.SESSION_READY, tMs = at)

    private fun toolCall(id: String) = BackendEvent(
        type = BackendEventType.TOOL_CALL, tMs = 1, callId = id, name = "delegate_to_chat",
        arguments = JsonObject(mapOf("request" to JsonPrimitive("toronto events"))),
    )

    private fun started(item: String) = BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = item)

    private fun final(item: String, text: String) =
        BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 1, itemId = item, text = text)

    @Test
    fun theFirstStampedPluginEventAnchorsThePluginClockToTheHostsOnce() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val relay = relay()
            // Before any stamp (hello.ack and its like) there is nothing to anchor.
            relay.fromBackend(BackendEvent(type = BackendEventType.SESSION_READY))
            assertTrue(recorder.snapshot().none { it.name == CLOCK }, "an unstamped event anchors nothing")
            relay.fromBackend(sessionReady(300))
            relay.fromBackend(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 2, itemId = "item-a1"))
        }
        val clocks = recorder.snapshot().filter { it.name == CLOCK }
        assertEquals(1, clocks.size, "one anchor per call, not one per event: ${recorder.snapshot().map { it.name }}")
        val attrs = clocks.single().attrs
        assertEquals(TelemetryValue.Text("amphionlive"), attrs.getValue("backend"))
        assertEquals(TelemetryValue.Text("call-1"), attrs.getValue("callId"))
        assertEquals(TelemetryValue.Text("session.ready"), attrs.getValue("event"))
        assertEquals(0L, number(attrs, "atMs"), "the host clock when the stamp arrived")
        assertEquals(300L, number(attrs, "tMs"), "the plugin's own clock at that event")
    }

    @Test
    fun aDelegatedLineTheModelCalledIsTimedFromItsCheckingRowToItsDoneRow() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val relay = relay()
            relay.fromBackend(toolCall("delegate_1"))
            runCurrent()
            assertEquals(listOf("toronto events"), asked.map { it.stripEnvelopeReminders() })
            advanceTimeBy(AGENT_MS)
            runCurrent()
        }
        val rows = recorder.snapshot().filter { it.name == DELEGATION }.reversed()
        assertEquals(listOf("started", "done"), rows.map { phase(it) }, "${recorder.snapshot().map { it.name }}")
        val started = rows[0].attrs
        assertEquals(TelemetryValue.Text("delegate_1"), started.getValue("toolCallId"))
        assertEquals(TelemetryValue.Text("model"), started.getValue("origin"))
        assertEquals(0L, number(started, "atMs"))
        val done = rows[1].attrs
        assertEquals(TelemetryValue.Text("delegate_1"), done.getValue("toolCallId"))
        assertEquals(TelemetryValue.Text("model"), done.getValue("origin"))
        assertEquals(TelemetryValue.Text("ready"), done.getValue("outcome"))
        assertEquals(AGENT_MS, number(done, "latencyMs"), "from the checking row to the done row")
        // The rows the device reads are exactly what they always were.
        val deviceRows = out.mapNotNull { LiveVoiceBridge.decode(it)?.type }
            .filter { it == LiveEventType.ITEM_CREATED || it == LiveEventType.ITEM_DONE }
        assertEquals(listOf(LiveEventType.ITEM_CREATED, LiveEventType.ITEM_DONE), deviceRows)
    }

    @Test
    fun aDelegatedLineTheHostTookItselfIsReportedWithTheHostOrigin() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val relay = relay(
                judge = LiveLineJudge(FakeJev(delegates = true), VoiceAgentId("a"), "call-1", { true }, testScheduler.timeSource),
            )
            relay.fromBackend(started("item-u1"))
            relay.fromBackend(final("item-u1", "what's on in Toronto"))
            advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + 1)
            runCurrent()
            advanceTimeBy(AGENT_MS)
            runCurrent()
        }
        val rows = recorder.snapshot().filter { it.name == DELEGATION }.reversed()
        assertEquals(listOf("started", "done"), rows.map { phase(it) })
        val started = rows[0].attrs
        assertEquals(TelemetryValue.Text("host_1"), started.getValue("toolCallId"))
        assertEquals(TelemetryValue.Text("host"), started.getValue("origin"))
        assertEquals(LiveDelegationGate.MODEL_GRACE_MS, number(started, "atMs"), "the checking row is the grace window's end")
        val done = rows[1].attrs
        assertEquals(TelemetryValue.Text("host"), done.getValue("origin"))
        assertEquals(TelemetryValue.Text("ready"), done.getValue("outcome"))
        assertEquals(AGENT_MS, number(done, "latencyMs"), "the grace window is the gate's own wait, not the delegated line's time")
    }

    @Test
    fun aDelegatedLineThatFailsReportsTheFailedOutcomeWithItsLatency() = runTest {
        val failing = VoiceTurns { _, _, _, _ ->
            flow {
                delay(AGENT_MS)
                emit(VoiceReply.Finished(true))
            }
        }
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val relay = relay(turns = failing)
            relay.fromBackend(toolCall("delegate_1"))
            runCurrent()
            advanceTimeBy(AGENT_MS)
            runCurrent()
        }
        val done = recorder.snapshot().single { it.name == DELEGATION && phase(it) == "done" }
        assertEquals(TelemetryValue.Text("failed"), done.attrs.getValue("outcome"))
        assertEquals(TelemetryValue.Numeric(AGENT_MS), done.attrs.getValue("latencyMs"))
    }

    @Test
    fun aDelegatedLinesLatencyIsExactlyItsDoneStampMinusItsStartedStampOnAClockThatAdvancesEveryRead() = runTest {
        var reads = 0L
        val ticking = BackendCallRelay(backend, target, backgroundScope, turns, { out += it }, { true }, null) { reads++ }
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            ticking.fromBackend(toolCall("delegate_1"))
            runCurrent()
            advanceTimeBy(AGENT_MS)
            runCurrent()
        }
        val rows = recorder.snapshot().filter { it.name == DELEGATION }.reversed()
        assertEquals(listOf("started", "done"), rows.map { phase(it) })
        assertEquals(
            number(rows[1].attrs, "atMs") - number(rows[0].attrs, "atMs"), number(rows[1].attrs, "latencyMs"),
            "the started stamp that is logged is the one the latency counts from",
        )
    }

    private fun number(attrs: Map<String, TelemetryValue>, name: String): Long =
        (attrs.getValue(name) as TelemetryValue.Numeric).value.toLong()

    private fun phase(event: Telemetry.Event): String = (event.attrs.getValue("phase") as TelemetryValue.Text).value

    private companion object {
        const val CLOCK = "live.clock"
        const val DELEGATION = "live.delegation"
        const val AGENT_MS = 3_000L
    }
}
