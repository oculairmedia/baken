package com.letta.mobile.data.chat.voicecall

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine as HostLine
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord as HostRecord
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The chat reads exactly what the host writes: the real journal writer's text round-trips through the chat's parser. */
class VoiceCallJournalRenderParityTest {
    private val started = Instant.parse("2026-12-10T23:30:00Z").toEpochMilliseconds()

    @Test
    fun theHostsEntryParsesBackIntoTheSameCall() {
        val host = HostRecord(
            VoiceCallId("call-7f3a"), started, started + 125_000,
            listOf(
                HostLine(VoiceSpeaker.USER, 1_400, "Can you remind me to call the dentist tomorrow?"),
                HostLine(VoiceSpeaker.VOICE, 4_000, "Sure, I'll remind you tomorrow morning", interrupted = true),
                HostLine(VoiceSpeaker.VOICE, 118_000, "Noon it is."),
            ),
        )

        val record = assertNotNull(VoiceCallJournalEntry.parse(host.render()))

        assertEquals("call-7f3a", record.callId)
        assertEquals(125_000L, record.durationMs)
        assertEquals(
            listOf(
                VoiceCallLine(VoiceCallSpeaker.USER, 1_000, "Can you remind me to call the dentist tomorrow?"),
                VoiceCallLine(VoiceCallSpeaker.VOICE, 4_000, "Sure, I'll remind you tomorrow morning", cutOff = true),
                VoiceCallLine(VoiceCallSpeaker.VOICE, 118_000, "Noon it is."),
            ),
            record.lines,
        )
        val instruction = host.render().lines()[1]
        assertEquals(VoiceCallFixtures.entry().lines()[1], instruction, "the fixture's instruction is the host's")
    }

    @Test
    fun aTruncatedLongCallKeepsItsNewestLinesAndSaysSo() {
        val long = (0 until 40).map { HostLine(VoiceSpeaker.USER, it * 1_000L, "x".repeat(1_000)) }
        val host = HostRecord(VoiceCallId("call-long"), started, started + 60_000, long)
        val record = assertNotNull(VoiceCallJournalEntry.parse(host.render()))
        assertTrue(record.startOmitted)
        assertEquals(39_000L, record.lines.last().atMs)
    }
}
