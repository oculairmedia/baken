package com.letta.mobile.data.voice.backend

import com.letta.mobile.data.voice.backend.timing.StageScope
import com.letta.mobile.data.voice.backend.timing.StageTelemetry
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.TelemetryRecorder
import com.letta.mobile.util.TelemetryValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every plugin stage stamp lands once per call in the voice telemetry, so backends compare on latency. */
class StageTelemetryTest {
    @Test
    fun theLatencyTraceFixtureRecordsEachOfTheNineStagesOnceWithThePluginsOwnStamps() {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val stages = StageTelemetry(StageScope("personaplex", "call-3f6c1b2e"))
            BackendFixtures.load("latency-trace.json").frames.filter { !it.fromHost }
                .forEach { stages.observe(BackendFixtures.decode(it.frame!!)) }
            // A second turn repeats stages: one event per stage per call, so none of these add a line.
            stages.observe(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 99_000, itemId = "item-u9"))
        }
        val recorded = recorder.snapshot().filter { it.tag == StageTelemetry.TAG && it.name == StageTelemetry.EVENT }.reversed()
        val byStage = recorded.associate { stage(it) to (it.attrs.getValue("tMs") as TelemetryValue.Numeric).value.toLong() }
        assertEquals(
            listOf(
                "speech_start", "first_partial", "speech_end", "final_transcript", "reply_started", "first_audio_out",
                "barge_in_received", "audio_stopped_after_barge_in", "ended",
            ),
            recorded.map(::stage),
        )
        assertEquals(3_380L, byStage["speech_start"])
        assertEquals(9_410L, byStage["audio_stopped_after_barge_in"])
        assertEquals(15_000L, byStage["ended"])
        assertTrue(recorded.all { it.attrs["backend"] == TelemetryValue.Text("personaplex") })
    }

    @Test
    fun noWordsAudioOrPersonaIsRecorded() {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            val stages = StageTelemetry(StageScope("b", "c"))
            stages.observe(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 5, itemId = "u", text = "secret words"))
            stages.observe(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 9, itemId = "a", responseId = "r",
                    status = ResponseStatus.COMPLETED, text = "more secrets",
                ),
            )
        }
        val text = recorder.snapshot().joinToString { it.toLine() }
        assertTrue("secret" !in text && "more" !in text, text)
    }

    private fun stage(event: Telemetry.Event): String = (event.attrs.getValue("stage") as TelemetryValue.Text).value
}
