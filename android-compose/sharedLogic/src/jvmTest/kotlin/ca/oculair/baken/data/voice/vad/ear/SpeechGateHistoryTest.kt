package ca.oculair.baken.data.voice.vad.ear

import ca.oculair.baken.data.voice.plugin.runtime.Frame
import ca.oculair.baken.data.voice.plugin.NativeTurn
import ca.oculair.baken.data.voice.plugin.SpeechGate
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercises native delivery with the same synthetic microphone as the shared ear. */
class SpeechGateHistoryTest {
    @Test
    fun replyAndTailStayOutButAbandonedSpeechSurvives() {
        val delivered = mutableListOf<Short>()
        val turn = object : NativeTurn {
            override fun push(samples: ShortArray) { delivered.addAll(samples.toList()) }
            override fun partial() = null
            override fun finalText() = null
            override fun finish() = Unit
            override fun close() = Unit
        }
        SpeechGate(EndOfTurnPolicy(), ValueDetector(), duplex = true).use { gate ->
            frames(600, 40).forEach { gate.accept(Frame(it, outputActive = true), turn) }
            val tail = frames(600, 12)
            val abandoned = frames(700, 2) + frames(0, 10)
            (tail + abandoned + frames(900, 14)).forEach { gate.accept(Frame(it), turn) }
            assertFalse(frames(0, 32).all { gate.accept(Frame(it), turn) })
        }
        assertTrue(delivered.none { it.toInt() == 600 })
        assertTrue(delivered.any { it.toInt() == 700 })
        assertTrue(delivered.any { it.toInt() == 900 })
    }
}
