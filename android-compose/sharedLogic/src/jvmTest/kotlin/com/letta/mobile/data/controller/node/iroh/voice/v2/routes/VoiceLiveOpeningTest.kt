package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceLiveOpeningTest {
    private val session = """{"type":"session.created"}"""
    private val error = """{"type":"error"}"""
    private val endProposal = """{"type":"voice.end_proposed"}"""
    private val speech = """{"type":"input_audio_buffer.speech_started","item_id":"user"}"""
    private val greeting = """{"type":"response.created","response":{"id":"greeting"}}"""
    private val item = """{"type":"conversation.item.created","item":{"id":"opening","role":"assistant"}}"""
    private val audio = """{"type":"response.audio.delta","response_id":"greeting","item_id":"opening"}"""
    private val transcript = audio.replace("audio.delta", "audio_transcript.delta")
    private val done = """{"type":"response.done","response":{"id":"greeting"}}"""
    private val lateItem = item.replace("item.created", "item.done")
    private val reply = greeting.replace("greeting", "reply")

    @Test
    fun `nested output item id hides a later item completion`() {
        val added = """{"type":"response.output_item.added","response_id":"greeting","item":{"id":"opening"}}"""
        val frames = listOf(greeting, added, speech, lateItem, reply)
        assertEquals(listOf(speech, reply), frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `late delegation is hidden only for a known opening call id`() {
        val added = """{"type":"response.output_item.added","response_id":"greeting","item":{"type":"function_call","call_id":"hidden"}}"""
        val hidden = """{"type":"response.function_call_arguments.done","call_id":"hidden","name":"delegate_to_chat"""" +
            ""","arguments":"{\"request\":\"look this up\"}"}"""
        val visible = hidden.replace("hidden", "visible")
        val frames = listOf(greeting, added, speech, hidden, reply, visible)
        assertEquals(listOf(speech, reply, visible), frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `speech can interleave before the opening item without hiding the next answer item`() {
        val replyItem = item.replace("opening", "answer")
        val frames = listOf(greeting, speech, item, done, reply, replyItem)
        assertEquals(listOf(speech, reply, replyItem), frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `unseeded relay drops the opening even when it ends after speech starts`() {
        val filter = LiveOpeningFilter(seeded = false)
        val frames = listOf(session, greeting, item, audio, error, endProposal, speech, transcript, done, lateItem, reply)
        assertEquals(listOf(session, error, endProposal, speech, reply), frames.filterNot(filter::drops))
    }

    @Test
    fun `answer creation passes before the delayed speech event`() {
        val frames = listOf(session, greeting, done, reply, speech)
        assertEquals(listOf(session, reply, speech), frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `the entire second response passes even before speech is reported`() {
        val replyItem = item.replace("opening", "answer")
        val replyAudio = audio.replace("greeting", "reply").replace("opening", "answer")
        val replyDone = done.replace("greeting", "reply")
        val answer = listOf(reply, replyItem, replyAudio, replyDone, replyItem.replace("item.created", "item.done"))
        val frames = listOf(greeting, item, audio, transcript, done) + answer + listOf(lateItem, speech)
        assertEquals(answer + speech, frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `first response passes when speech was already reported`() {
        val frames = listOf(session, speech, reply)
        assertEquals(frames, frames.filterNot(LiveOpeningFilter(seeded = false)::drops))
    }

    @Test
    fun `seeded relay delivers the first answer without waiting for speech`() {
        val frames = listOf(session, greeting, item, audio, transcript, done, lateItem)
        assertEquals(frames, frames.filterNot(LiveOpeningFilter(seeded = true)::drops))
    }
}
