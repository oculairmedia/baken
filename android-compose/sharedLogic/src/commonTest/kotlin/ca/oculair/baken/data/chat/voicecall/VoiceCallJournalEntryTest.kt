package ca.oculair.baken.data.chat.voicecall

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The journal entry a finished live call files is read into a typed call; anything else is not a call. */
class VoiceCallJournalEntryTest {
    @Test
    fun unicodeSeparatorsStayInsideSpokenText() {
        val words = "first\u2028second\u2029third"
        val entry = VoiceCallFixtures.entry(lines = listOf("[00:01] user: $words"))
        assertEquals(words, assertNotNull(VoiceCallJournalEntry.parse(entry)).lines.single().text)
    }

    @Test
    fun anEntryParsesIntoTheCallItsLinesAndItsLength() {
        val record = assertNotNull(VoiceCallJournalEntry.parse(VoiceCallFixtures.entry()))

        assertEquals(VoiceCallFixtures.CALL_ID, record.callId)
        assertEquals(Instant.parse(VoiceCallFixtures.STARTED), record.startedAt)
        assertEquals(Instant.parse(VoiceCallFixtures.ENDED), record.endedAt)
        assertEquals(125_000L, record.durationMs)
        assertEquals(
            listOf(
                VoiceCallLine(VoiceCallSpeaker.USER, 1_000, "Can you remind me to call the dentist tomorrow?"),
                VoiceCallLine(VoiceCallSpeaker.VOICE, 4_000, "Sure, I'll remind you tomorrow morning", cutOff = true),
                VoiceCallLine(VoiceCallSpeaker.USER, 6_000, "Actually make it at noon."),
                VoiceCallLine(VoiceCallSpeaker.VOICE, 118_000, "Noon it is."),
            ),
            record.lines,
        )
        assertTrue(record.lines.none { "voice_call" in it.text || "Noted" in it.text }, "no markup or instruction in the lines")
    }

    @Test
    fun aLongCallKeepsItsOmissionMarkAndOnlyTheLinesKept() {
        val record = assertNotNull(VoiceCallJournalEntry.parse(VoiceCallFixtures.entry(omitted = true)))
        assertTrue(record.startOmitted)
        assertEquals(VoiceCallFixtures.LINES.size, record.lines.size)
    }

    @Test
    fun aMalformedEntryIsNotACall() {
        val malformed = listOf(
            "Noted.",
            VoiceCallFixtures.entry(lines = VoiceCallFixtures.LINES + "an unexpected line"),
            VoiceCallFixtures.entry().replace(VoiceCallFixtures.STARTED, "yesterday"),
            VoiceCallFixtures.entry().replace(VoiceCallFixtures.ENDED, "2026-12-10T23:00:00Z"),
            VoiceCallFixtures.entry().replace(VoiceCallFixtures.CALL_ID, ""),
            VoiceCallFixtures.entry(lines = emptyList()),
            VoiceCallFixtures.entry(instruction = null),
            VoiceCallFixtures.entry(instruction = null, omitted = true),
            VoiceCallFixtures.entry().replace("<voice_call call=", "<voice_call extra=\"1\" call="),
            VoiceCallFixtures.entry().removeSuffix("</voice_call>"),
            "Before the block\n" + VoiceCallFixtures.entry(),
            VoiceCallFixtures.entry() + "\nand after it",
        )
        malformed.forEach { assertNull(VoiceCallJournalEntry.parse(it), "not a call: ${it.take(40)}") }
    }

    @Test
    fun aReminderEnvelopeAroundTheEntryIsNotPartOfIt() {
        val wrapped = "<system-reminder>\nchannel metadata\n</system-reminder>\n" + VoiceCallFixtures.entry()
        assertEquals(VoiceCallFixtures.CALL_ID, VoiceCallJournalEntry.parse(wrapped)?.callId)
    }
}
