package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Regression test for letta-mobile-za5mm: the harness collector must subscribe synchronously
 * before any immediate stray segment can emit into the hot (replay = 0) mouth event flow.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceHostMouthSubscriptionRaceTest {

    @Test
    fun immediateStraySegmentFailureIsObservedEvenWhenCollectorDispatcherIsPaused() = runTest {
        val mouthDispatcher = UnconfinedTestDispatcher(testScheduler)
        val pausedCollector = StandardTestDispatcher(testScheduler)
        val harness = VoiceHostMouthHarness(
            dispatcher = mouthDispatcher,
            collectorDispatcher = pausedCollector,
        )
        try {
            harness.speakStray("Nobody sent audio for this.")
            advanceUntilIdle()
            val failure = harness.events.filterIsInstance<VoiceMouthEvent.Failed>().single()
            assertEquals(VoiceErrorCode.SYNTHESIS_FAILED, failure.error.code)
            assertEquals(1L, failure.id.value)
        } finally {
            harness.mouth.stop()
            harness.close()
        }
    }
}
