package ca.oculair.baken.ui.markdown.speech

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.output.SpokenSegment
import ca.oculair.baken.data.voice.speech.SentenceChunker
import ca.oculair.baken.ui.chat.voice.PlaybackEdge
import ca.oculair.baken.ui.chat.voice.messagePieces
import ca.oculair.baken.ui.chat.voice.speakableReply
import ca.oculair.baken.ui.chat.voice.spokenReply
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamingSpeechTest {
    private val history = mutableListOf<SpokenSegment>()
    private val edge = PlaybackEdge()

    private fun play(id: String, text: String, aliases: Set<String>, source: String): Int {
        val start = history.size * 1000L
        history += SpokenSegment(history.size, VoiceText(text), start, 1000L, null, VoiceTimelineId(id))
        val pieces = messagePieces(history, id, aliases)
        val index = SpeechIndex(source, ::speakableReply)
        val counts = spokenCounts(spokenReply(pieces))
        val blocks = source.split("\n").filter(String::isNotBlank).map { line ->
            index.block(source.indexOf(line), line.removePrefix("- "))
        }
        val positions = (0..10).map { tick ->
            val offset = edge.read(pieces, start + tick * 100L, true)
            blocks.sumOf { it.edge(counts[offset]) }
        }
        assertTrue(positions.zipWithNext().all { (a, b) -> a <= b })
        history[history.lastIndex] = history.last().copy(finishedAtMs = start + 1000L)
        return positions.last()
    }

    @Test
    fun streamedListConfirmedDuringPlaybackThenToolAndSecondMessage() {
        val intro = "Here are the steps."
        val list = "- Open settings.\n- Choose voice."
        val source = "$intro\n\n$list"
        val aliases = setOf("live", "stored")
        val chunker = SentenceChunker()
        val pieces = source.chunked(7).flatMap { chunker.push(VoiceText(it)) } + chunker.flush()
        assertTrue(pieces.size > 1)
        var previous = 0
        pieces.forEachIndexed { i, piece ->
            val id = if (i == 0) "live" else "stored"
            val lit = play(id, piece.value, aliases, if (i == 0) intro else source)
            assertTrue(lit >= previous)
            previous = lit
        }
        assertEquals(intro.length + "Open settings.Choose voice.".length, previous)
        // The tool contributes no audio; a new message in this run starts its own count.
        assertEquals(5, play("after-tool", "Done.", emptySet(), "Done."))
        assertTrue(messagePieces(history, "stored", aliases).isEmpty())
    }

    @Test
    fun durationRevisionCannotUnlightWords() {
        val first = SpokenSegment(0, VoiceText("1234567890"), 0, 1000, null, VoiceTimelineId("a"))
        assertEquals(7, edge.read(listOf(first), 700, true))
        assertEquals(7, edge.read(listOf(first.copy(audioDurationMs = 2000)), 800, true))
        assertEquals(10, edge.read(listOf(first.copy(finishedAtMs = 900)), 900, true))
    }

    @Test
    fun confirmationAndGrowthPreserveTheCurrentPiece() {
        val piece = SpokenSegment(0, VoiceText("Open settings."), 0, 1000, null, VoiceTimelineId("live"))
        val playing = listOf(piece)
        val aliases = setOf("live", "stored")
        assertTrue(messagePieces(playing, "stored", emptySet()).isEmpty())
        assertEquals(playing, messagePieces(playing, "stored", aliases))
        val grown = listOf("Open settings.", "Open settings.\n\nChoose voice.")
        val positions = grown.map { source -> SpeechIndex(source, ::speakableReply).block(0, "Open settings.").edge(6) }
        assertEquals(listOf(7, 7), positions)
        assertTrue(messagePieces(playing + piece.copy(messageId = null), "stored", aliases).isEmpty())
    }

    @Test
    fun shortenedSpeechAndUnknownDurationHaveDistinctEdges() {
        val source = "Open settings.\n\nChoose voice."
        val index = SpeechIndex(source, ::speakableReply)
        val tail = index.block(source.indexOf("Choose"), "Choose voice.")
        val shortened = SpokenSegment(0, VoiceText("Open settings."), 0, null, null, VoiceTimelineId("live"))
        val end = edge.read(listOf(shortened), 0, true)
        assertEquals(shortened.text.value.length, end)
        assertEquals(0, tail.edge(spokenCounts(shortened.text.value)[end]))
    }

    @Test
    fun missingIdentityOnlyInheritsWithinTheSameKnownTurn() {
        val turn = VoiceTurnRef("one")
        val first = SpokenSegment(0, VoiceText("First"), 0, 100, 100, VoiceTimelineId("a"), turn)
        val next = first.copy(index = 1, messageId = null, startedAtMs = 100, finishedAtMs = null)
        val same = listOf(first, next)
        assertEquals(same, messagePieces(same, "a", emptySet()))
        assertTrue(messagePieces(same + next.copy(ownerTurn = VoiceTurnRef("two")), "a", emptySet()).isEmpty())
    }
}
