package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.LiveOpeningFilter
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.backend.timing.StageTrace
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * The legacy shim is behaviour-preserving: for each reference trace of `docs/reference/contracts/fixtures/voice-live-reference/`,
 * the frames the legacy adapter sends reach the device as the same client-facing event sequence whether they go straight through
 * (what the host did before the port: the opening filter, nothing else) or through the shim, the contract, and the host relay.
 * "Client-facing" means what the client protocol reads: an event type the client does not know is dropped on both sides, and
 * the call id the adapter minted is the host's now.
 */
class LegacyEquivalenceTest {
    @Test
    fun everyReferenceTraceReachesTheDeviceAsTheSameEventSequenceThroughThePort() = runTest {
        assertTrue(ReferenceTraces.names.size >= TRACE_COUNT, "the reference pack has its traces: ${ReferenceTraces.names}")
        for (name in ReferenceTraces.names) {
            val frames = TraceScript(ReferenceTraces.load(name)).frames()
            assertEquals(direct(frames, seeded(name)), throughThePort(frames, seeded(name)), "client-facing events of $name")
        }
    }

    @Test
    fun theTracesExerciseRepliesHelpersAndInterruptions() {
        val types = ReferenceTraces.names.flatMap { TraceScript(ReferenceTraces.load(it)).frames() }
            .mapNotNull { LiveVoiceBridge.decode(it)?.type }.toSet()
        assertTrue(
            types.containsAll(
                setOf(
                    LiveEventType.RESPONSE_AUDIO_DELTA, LiveEventType.ITEM_CREATED, LiveEventType.ITEM_DONE,
                    LiveEventType.SPEECH_STARTED, LiveEventType.ITEM_TRUNCATED, LiveEventType.RESPONSE_DONE,
                ),
            ),
            "the replay is not vacuous: $types",
        )
    }

    @Test
    fun theContractEventsTheShimMakesKeepTheStageClockInOrderOnEveryTrace() {
        for (name in ReferenceTraces.names) {
            val clock = TickClock()
            val shim = LegacyToContract(LegacyNegotiation(NEGOTIATED), clock::tick)
            val events = TraceScript(ReferenceTraces.load(name)).frames().flatMap { shim.translate(it) } + shim.finish()
            val trace = StageTrace.of(events)
            assertEquals(emptyList(), trace.violations, "stage ordering of $name")
        }
    }

    private fun seeded(name: String) = ReferenceTraces.load(name)["opening_seed"].toString() != "null"

    /** The adapter's frames as the device saw them before the port. */
    private fun direct(frames: List<String>, seeded: Boolean): List<String> {
        val opening = LiveOpeningFilter(seeded)
        return frames.filterNot(opening::drops).mapNotNull { clientFacing(it) }
    }

    private suspend fun TestScope.throughThePort(frames: List<String>, seeded: Boolean): List<String> {
        val clock = TickClock()
        val shim = LegacyToContract(LegacyNegotiation(NEGOTIATED), clock::tick)
        val opening = LiveOpeningFilter(seeded)
        val out = mutableListOf<String>()
        val target = RelayedCallTarget(VoiceCallId("call-host"), AgentId("agent"), ConversationId("conv"), "legacy")
        val relay = BackendCallRelay(FakeBackendCall(), target, backgroundScope, null, { out += it }, { !opening.drops(it) })
        (frames.flatMap { shim.translate(it) } + shim.finish()).forEach { relay.fromBackend(it) }
        return out.mapNotNull { clientFacing(it) }
    }

    /** One line per event the client reads: its type and the fields the client protocol uses. Null for what it ignores. */
    private fun clientFacing(frame: String): String? {
        val event = LiveVoiceBridge.decode(frame) ?: return null
        if (event.type == LiveEventType.UNKNOWN) return null
        return key(event)
    }

    private fun key(e: LiveEvent): String = listOf(
        e.type.wire, e.itemId, e.previousItemId, e.contentIndex, e.audioStartSample?.value, e.audioEndSample?.value, e.responseId,
        e.sampleOffset?.value, e.delta, e.audioSamples?.value, e.response?.id, e.response?.status?.takeIf { it.wire != "unknown" }?.wire,
        e.item?.let { listOf(it.id, it.type.wire, it.role, it.name, it.phase?.wire, it.text, it.transcript) },
        e.reason, e.error?.code, e.proposalId?.value, e.graceMs, e.session?.sampleRateHz, e.session?.inputAudioFormat?.wire,
    ).joinToString("|")

    private companion object {
        const val TRACE_COUNT = 11
        val NEGOTIATED = setOf("tools", "playback_feedback", "barge_in_resume", "input_control", "session_update", "end_proposals")
    }
}
