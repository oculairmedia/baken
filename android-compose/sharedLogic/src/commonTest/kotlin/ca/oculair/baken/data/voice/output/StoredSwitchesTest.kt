package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/**
 * The two switches are the person's: they survive a new session and a restart (a new setup store over
 * the same settings), and nothing but the two switches sets them.
 */
class StoredSwitchesTest {
    private fun store(settings: InMemorySecureSettingsStore) = VoiceSetupStore(settings, null)

    /** A session's controls over [settings], as the controller builds them. */
    private fun controls(settings: InMemorySecureSettingsStore, store: VoiceSetupStore): VoiceSessionControls =
        VoiceSessionControls(
            TestTimeSource(),
            MutableStateFlow(SpeechSpeed.Normal),
            saveSpeed = {},
            storedMicrophoneOff = store.switches().microphoneOff,
            saveMicrophoneOff = { off -> store.switches().microphoneTurned(off) },
            storedReadAloudOff = !store.switches().readAloud,
            saveReadAloudOff = { muted -> store.switches().readAloudTurned(!muted) },
        )

    @Test
    fun bothSwitchesStartOnForSomeoneWhoNeverTouchedThem() = runBlocking {
        val settings = InMemorySecureSettingsStore()
        val store = store(settings)
        assertFalse(store.switches().microphoneOff, "the microphone is on")
        assertTrue(store.switches().readAloud, "replies are read aloud")
        val controls = controls(settings, store)
        assertFalse(controls.microphoneMuted.value)
        assertFalse(controls.speakerMuted.value)
        assertEquals(emptyList(), controls.spokenProgress.value)
    }

    @Test
    fun theSwitchesOutliveTheSessionAndARestart() = runBlocking {
        val settings = InMemorySecureSettingsStore()
        val first = controls(settings, store(settings))
        first.setMicrophoneMuted(true)
        first.setSpeakerMuted(true)
        first.endSession()
        assertTrue(first.microphoneMuted.value, "ending a session leaves the switches alone")
        assertTrue(first.speakerMuted.value)
        // A restart: a new store and a new session over the same settings.
        val restarted = store(settings)
        assertTrue(restarted.switches().microphoneOff)
        assertFalse(restarted.switches().readAloud)
        val second = controls(settings, restarted)
        assertTrue(second.microphoneMuted.value, "the microphone is still off")
        assertTrue(second.speakerMuted.value, "read aloud is still off")
        second.setMicrophoneMuted(false)
        second.setSpeakerMuted(false)
        val third = store(settings)
        assertFalse(third.switches().microphoneOff)
        assertTrue(third.switches().readAloud)
    }

    @Test
    fun nothingElseTurnsTheSwitchesOff() = runBlocking {
        val settings = InMemorySecureSettingsStore()
        val store = store(settings)
        // Everything else the setup stores: the speed, the wake phrase, the end-of-turn silence, the endpoint.
        store.setSpeechSpeed(SpeechSpeed(1.25f))
        store.setPipelineAndWakeWord(store.setup.value.pipeline, wakeWord = true)
        store.setEndOfTurnSilence(store.setup.value.tuning.endOfTurnSilence)
        store.clearEndpoint()
        assertFalse(store.switches().microphoneOff, "the microphone is still on")
        assertTrue(store.switches().readAloud, "replies are still read aloud")
    }
}
