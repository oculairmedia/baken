package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.BargeInSource
import com.letta.mobile.data.voice.backend.wire.ToolErrorCode
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How the legacy Realtime frames map to contract events, and back. */
class LegacyShimTest {
    private val clock = TickClock()
    private val negotiated = setOf("tools", "playback_feedback", "barge_in_resume", "end_proposals")
    private val shim = LegacyToContract(LegacyNegotiation(negotiated), clock::tick)

    private fun types(frames: List<String>) = frames.flatMap { shim.translate(it) }

    @Test
    fun aReplyBecomesStartedTextAudioWithSampleCountsAndDone() {
        val events = types(
            listOf(
                """{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}""",
                """{"type":"conversation.item.created","item":{"id":"item_a1","type":"message","role":"assistant"}}""",
                """{"type":"response.audio_transcript.delta","response_id":"resp_1","item_id":"item_a1","delta":"Hi"}""",
                audio(0, 3_840), audio(1_920, 7_680),
                """{"type":"response.audio.done","response_id":"resp_1","item_id":"item_a1","audio_samples":3840}""",
                """{"type":"response.done","response":{"id":"resp_1","status":"completed"}}""",
            ),
        )
        assertEquals(
            listOf(
                BackendEventType.REPLY_STARTED, BackendEventType.REPLY_TEXT, BackendEventType.REPLY_AUDIO,
                BackendEventType.REPLY_AUDIO, BackendEventType.REPLY_DONE,
            ),
            events.map { it.type },
        )
        assertEquals(listOf(1_920L, 1_920L), events.filter { it.type == BackendEventType.REPLY_AUDIO }.map { it.samples!!.value })
        val done = events.last()
        assertEquals(ResponseStatus.COMPLETED, done.status)
        assertEquals(3_840L, done.audioSamples!!.value)
        assertNull(done.audioStoppedMs, "a completed reply has no stop time")
        assertEquals(events.map { it.tMs }.sortedBy { it }, events.map { it.tMs }, "stamps never go back")
    }

    @Test
    fun speechOverAReplyIsAResumableBargeInAndACutReplyReportsWhenItsAudioStopped() {
        val events = types(
            listOf(
                """{"type":"response.created","response":{"id":"resp_1"}}""",
                """{"type":"conversation.item.created","item":{"id":"item_a1","type":"message","role":"assistant"}}""",
                audio(0, 3_840),
                """{"type":"input_audio_buffer.speech_started","item_id":"item_u2","audio_start_sample":96000}""",
                """{"type":"response.done","response":{"id":"resp_1","status":"incomplete"}}""",
            ),
        )
        val barge = events.single { it.type == BackendEventType.BARGE_IN }
        assertEquals("item_a1", barge.replyItemId)
        assertEquals("item_u2", barge.userItemId)
        assertEquals(BargeInSource.PLUGIN, barge.source)
        assertEquals(true, barge.resumable)
        val done = events.last()
        assertEquals(ResponseStatus.INCOMPLETE, done.status)
        assertTrue(done.audioStoppedMs!! >= barge.tMs!!, "audio stopped at or after the interruption")
    }

    @Test
    fun aTruncationWaitsForTheWordsHeardAndGoesOutAsOneEvent() {
        shim.translate("""{"type":"conversation.item.created","item":{"id":"item_a1","type":"message","role":"assistant"}}""")
        shim.translate("""{"type":"response.created","response":{"id":"resp_1"}}""")
        val truncated = """{"type":"conversation.item.truncated","item_id":"item_a1","content_index":0,"audio_end_sample":2880}"""
        assertEquals(emptyList(), shim.translate(truncated))
        val merged = shim.translate(
            """{"type":"conversation.item.done","item":{"id":"item_a1","type":"message","role":"assistant","transcript":"Well, the"}}""",
        ).single()
        assertEquals(BackendEventType.ITEM_TRUNCATED, merged.type)
        assertEquals(2_880L, merged.playedSamples!!.value)
        assertEquals("Well, the", merged.text)
    }

    @Test
    fun aDelegationCallAndAHelperRowCarryOver() {
        val frame = """{"type":"response.function_call_arguments.done","name":"delegate_to_chat","call_id":"delegate_1",""" +
            """"arguments":"{\"request\":\"look it up\"}"}"""
        val call = shim.translate(frame).single()
        assertEquals(BackendEventType.TOOL_CALL, call.type)
        assertEquals("look it up", call.arguments!!["request"].toString().trim('"'))
        val helper = """{"type":"conversation.item.created","item":{"id":"helper_7","type":"function_call",""" +
            """"name":"lookup","phase":"ready","text":"x"}}"""
        val row = shim.translate(helper).single()
        assertEquals(BackendEventType.TOOL_STATUS, row.type)
        assertEquals("helper_7", row.callId)
    }

    @Test
    fun anAdapterErrorBecomesATypedFatalErrorAndTheEndKeepsItsReason() {
        val error = shim.translate("""{"type":"error","error":{"type":"error","code":"voice.busy"}}""").single().error!!
        assertEquals(BackendErrorCode.BUSY, error.code)
        assertTrue(error.fatal && error.retryable)
        val ended = shim.translate("""{"type":"voice.ended","reason":"user_goodbye"}""").single()
        assertEquals(BackendEndReason.USER_GOODBYE, ended.reason)
    }

    @Test
    fun hostEventsBecomeTheFramesTheAdapterReads() {
        val output = """{"type":"conversation.item.create","item":{"type":"function_call_output","call_id":"delegate_1",""" +
            """"output":"{\"text\":\"done\"}"}}"""
        assertEquals(
            output,
            ContractToLegacy.frame(BackendEvent(type = BackendEventType.TOOL_RESULT, callId = "delegate_1", text = "done")),
        )
        assertTrue(
            ContractToLegacy.frame(BackendEvent(type = BackendEventType.TOOL_ERROR, callId = "delegate_1", code = ToolErrorCode.BUSY))!!
                .contains("""\"error\":\"voice.busy\""""),
        )
        assertEquals(
            """{"type":"voice.end","reason":"user"}""",
            ContractToLegacy.frame(BackendEvent(type = BackendEventType.END, reason = BackendEndReason.CLIENT_END)),
        )
        assertNull(ContractToLegacy.frame(BackendEvent(type = BackendEventType.HELLO)))
    }

    private fun audio(offset: Int, granule: Long): String {
        val page = com.letta.mobile.data.voice.audio.opus.OggOpusWriter().page(ByteArray(8), granule)
        val chunk = kotlin.io.encoding.Base64.encode(page)
        return """{"type":"response.audio.delta","response_id":"resp_1","item_id":"item_a1","content_index":0,""" +
            """"sample_offset":$offset,"delta":"$chunk"}"""
    }
}
