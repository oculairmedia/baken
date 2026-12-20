package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression test for letta-mobile-0rczm: events emitted before mouth.stop() returns must be
 * delivered synchronously to the harness before stop() returns, so settling after stop() never
 * observes a stale pre-stop buffered event as an extra post-stop report.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceHostMouthStopRaceTest {

    @Test
    fun stopNeverObservesStalePreStopBufferedReportAfterReturning() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = VoiceHostMouthHarness(dispatcher)
        try {
            harness.host(listOf(SaidSentence("One.", 100), SaidSentence("Two.", 100)))
            harness.speakAll(listOf("One.", "Two."))
            runCurrent()
            harness.mouth.stop()
            val reportedAtStop = harness.events.size
            advanceUntilIdle()
            assertTrue(
                harness.events.filterIsInstance<VoiceMouthEvent.Failed>().isEmpty(),
                "stop must not report any failure",
            )
            assertEquals(
                reportedAtStop,
                harness.events.size,
                "no buffered pre-stop event may arrive after stop() returns",
            )
        } finally {
            harness.mouth.stop()
            harness.close()
        }
    }
}
