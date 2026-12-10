package com.letta.mobile.cli.commands

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The judge decides whether a recorded call passes the five wire checks. Each test builds a call that is good except for one
 * thing and asserts the judge names exactly that thing: a judge that cannot fail proves nothing.
 */
class VoiceLiveProofJudgeTest {
    private val ms = TimeUnit.MILLISECONDS.toNanos(1)
    private val opus = byteArrayOf(1, 2, 3)

    /** A decoder that says every item decodes to the samples of its bytes' count times 480 (so tests choose the count by length). */
    private val decode: (ByteArray) -> Long = { it.size * 480L }

    private fun frame(type: String, atMs: Long, item: String? = null, response: String? = null, audio: ByteArray? = null,
                      samples: Long? = null, endSample: Long? = null, reason: String? = null, error: String? = null) =
        RecordedFrame(atMs * ms, type, itemId = item, responseId = response, audio = audio, audioSamples = samples,
            audioEndSample = endSample, reason = reason, errorCode = error)

    private fun goodCall(mutate: (MutableList<RecordedFrame>) -> Unit = {}, truncate: TruncateAttempt? = TruncateAttempt("a2", 9600, 8_000 * ms),
                         end: EndOutcome = EndOutcome(20_000 * ms, true, true, true, true)): CallTranscript {
        val frames = mutableListOf(
            frame("session.created", 400),
            frame("input_audio_buffer.speech_stopped", 3_000, item = "u1"),
            frame("response.created", 4_000, response = "r2"),
            frame("response.audio.delta", 4_010, item = "a2", response = "r2", audio = opus),
            frame("response.audio.delta", 4_030, item = "a2", response = "r2", audio = opus),
            frame("conversation.item.truncated", 8_020, item = "a2", endSample = 9_600),
            frame("response.audio.done", 8_021, item = "a2", samples = 2 * opus.size * 480L),
            frame("response.done", 8_022),
            frame("input_audio_buffer.speech_stopped", 12_000, item = "u3"),
            frame("response.created", 13_000, response = "r4"),
            frame("response.audio.delta", 13_010, item = "a4", response = "r4", audio = opus),
            frame("response.audio.done", 13_500, item = "a4", samples = opus.size * 480L),
            frame("response.done", 13_501),
            frame("voice.ended", 19_000, reason = "client_end"),
        )
        mutate(frames)
        return CallTranscript(frames, 0, listOf(TurnMark(1, 500 * ms), TurnMark(2, 10_000 * ms)), truncate, end)
    }

    private fun verdict(call: CallTranscript) = ProofJudge.judge(call, decode)

    @Test fun aGoodCallPassesAndIsMeasured() {
        val judged = verdict(goodCall())
        assertEquals(emptyList<String>(), judged.failures)
        assertEquals(400L, judged.liveStartToSessionCreatedMs)
        assertEquals(listOf(1_000L, 1_000L), judged.stops.map { it.speechStoppedToResponseCreatedMs })
        assertEquals(listOf(10L, 10L), judged.replies.map { it.responseCreatedToFirstDeltaMs })
        assertEquals(0, judged.truncate?.deltasAfterAck)
    }

    @Test fun sessionCreatedPastTenSecondsFails() {
        val judged = verdict(goodCall({ f -> f[0] = frame("session.created", 10_500) }))
        assertTrue(judged.failures.single { it.startsWith("session_created_slow") }.contains("10500ms"))
    }

    @Test fun noSessionCreatedFails() {
        val judged = verdict(goodCall({ f -> f.removeAt(0) }))
        assertTrue("session_created_missing" in judged.failures)
    }

    @Test fun aReplyWhoseAnnouncedSamplesDifferFromWhatItDecodesToFails() {
        val judged = verdict(goodCall({ f -> f[11] = frame("response.audio.done", 13_500, item = "a4", samples = 999) }))
        assertTrue(judged.failures.any { it.startsWith("decode_mismatch:a4 announced=999 decoded=1440") }, judged.failures.toString())
    }

    @Test fun anItemThatDecodesToNothingFails() {
        val judged = ProofJudge.judge(goodCall()) { -1 }
        assertTrue(judged.failures.any { it.startsWith("audio_not_decodable") }, judged.failures.toString())
    }

    @Test fun aDeltaAfterTheTruncateAcknowledgementFails() {
        val judged = verdict(goodCall({ f -> f.add(6, frame("response.audio.delta", 8_100, item = "a2", response = "r2", audio = opus)) }))
        assertEquals(1, judged.truncate?.deltasAfterAck)
        assertTrue("truncate_late_deltas:1" in judged.failures)
    }

    @Test fun aMissingTruncateAcknowledgementFails() {
        val judged = verdict(goodCall({ f -> f.removeIf { it.type == "conversation.item.truncated" } }))
        assertTrue(judged.failures.any { it.startsWith("truncate_no_ack") })
    }

    @Test fun aTruncateAcknowledgedAtAnotherSampleFails() {
        val judged = verdict(goodCall({ f -> f[5] = frame("conversation.item.truncated", 8_020, item = "a2", endSample = 100) }))
        assertTrue(judged.failures.any { it.startsWith("truncate_ack_sample:100") })
    }

    @Test fun noTruncateAttemptFails() {
        assertTrue("truncate_not_attempted" in verdict(goodCall(truncate = null)).failures)
    }

    @Test fun noReplyToTheSecondTurnFails() {
        val judged = verdict(goodCall({ f -> f.removeIf { it.responseId == "r4" || it.itemId == "a4" } }))
        assertTrue("turn2_no_reply" in judged.failures, judged.failures.toString())
    }

    @Test fun aSecondReplyWithoutAudioFails() {
        val judged = verdict(goodCall({ f -> f.removeIf { it.type == "response.audio.delta" && it.responseId == "r4" } }))
        assertTrue("turn2_reply_without_audio" in judged.failures, judged.failures.toString())
    }

    @Test fun anErrorFrameFails() {
        val judged = verdict(goodCall({ f -> f.add(1, frame("error", 900, error = "voice.busy")) }))
        assertTrue("error_frame:voice.busy" in judged.failures)
    }

    @Test fun eachEndCheckFailsOnItsOwn() {
        fun failures(end: EndOutcome) = verdict(goodCall(end = end)).failures
        assertTrue("end_no_voice_ended" in failures(EndOutcome(0, false, true, true, true)))
        assertTrue("end_live_end_not_ok" in failures(EndOutcome(0, true, false, true, true)))
        assertTrue("end_state_not_none" in failures(EndOutcome(0, true, true, false, true)))
        assertTrue("end_adapter_still_busy" in failures(EndOutcome(0, true, true, true, false)))
    }

    @Test fun aCallThatEndsForAnotherReasonThanTheClientsFails() {
        val judged = verdict(goodCall({ f -> f[f.lastIndex] = frame("voice.ended", 19_000, reason = "error") }))
        assertTrue("end_reason:error" in judged.failures)
    }

    @Test fun contextEvidenceNeedsBothLogsWithOneDigest() {
        val full = ContextEvidence("d1", true, "d1", true, "d1")
        assertNull(full.problem())
        assertEquals("context_not_sent_by_host", full.copy(hostSentDigest = null).problem())
        assertEquals("context_not_applied_by_adapter", full.copy(adapterAppliedDigest = null).problem())
        assertEquals("context_digest_differs", full.copy(adapterAppliedDigest = "d2").problem())
        assertEquals("context_not_named", full.copy(adapterAppliedNamed = false).problem())
        assertEquals("context_digest_not_expected", full.copy(expectedDigest = "d9").problem())
    }
}
