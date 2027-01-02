package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/**
 * Read aloud through a live call's speaker: the call follows the switch while it plays, and a call
 * started with read aloud off is silent but still plays at the call's own pace.
 */
class LiveCallReadAloudTest {
    private val stored = Stored(microphoneOff = false, readAloud = true)

    /** The stored switches, as the setup store hands them out. */
    private class Stored(var microphoneOff: Boolean, var readAloud: Boolean)

    /** The switches as the setup store hands them out, recording what the person sets. */
    private fun liveSwitches() = VoiceSwitches(
        microphoneOff = stored.microphoneOff,
        readAloud = stored.readAloud,
        saveMicrophoneOff = { stored.microphoneOff = it },
        saveReadAloud = { stored.readAloud = it },
    )

    /** A session's controls over [switches], as the controller builds them. */
    private fun controls(switches: VoiceSwitches): VoiceSessionControls =
        VoiceSessionControls(
            TestTimeSource(),
            MutableStateFlow(SpeechSpeed.Normal),
            saveSpeed = {},
            storedMicrophoneOff = switches.microphoneOff,
            saveMicrophoneOff = { off -> switches.microphoneTurned(off) },
            storedReadAloudOff = !switches.readAloud,
            saveReadAloudOff = { muted -> switches.readAloudTurned(!muted) },
        )

    @Test
    fun aLiveCallFollowsReadAloudForItsWholeLength() = runBlocking {
        val controls = controls(liveSwitches())
        val player = RecordingPlayer()
        // As the controller gives it to a call: the live playback follows the switch while it plays.
        val speaker = controls.speaker(player)
        speaker.play(chunksOf(8)) { }
        assertEquals(listOf(8), player.played, "read aloud on: the call is heard")
        controls.setSpeakerMuted(true)
        speaker.play(chunksOf(4)) { }
        assertEquals(listOf(8, 4), player.played, "read aloud off mid-call: the call goes on, silently")
        assertTrue(player.mutes.last(), "the player was told to go silent, not to drop sound")
        controls.setSpeakerMuted(false)
        speaker.play(chunksOf(2)) { }
        assertEquals(listOf(8, 4, 2), player.played, "and comes back when it is switched on")
        assertFalse(player.mutes.last(), "the player is unmuted again")
    }

    @Test
    fun aLiveCallStartedWithReadAloudOffIsSilentUntilItIsSwitchedOn() = runBlocking {
        val controls = controls(liveSwitches())
        controls.setSpeakerMuted(true)
        val player = RecordingPlayer()
        val speaker = controls.speaker(player)
        speaker.play(chunksOf(8)) { }
        assertEquals(listOf(true), player.mutes, "the call's speaker is muted from its first sound")
        assertEquals(listOf(8), player.played, "its audio still plays, silently, at the call's own pace")
        controls.setSpeakerMuted(false)
        speaker.play(chunksOf(4)) { }
        assertFalse(player.mutes.last(), "switched on, the call is heard")
    }

    private fun chunksOf(samples: Int) = flowOf(PcmChunk(ShortArray(samples), PcmFormat()))

    /** A speaker that records every stream it is given and every mute it is told. */
    private class RecordingPlayer : AudioPlayer {
        val played = mutableListOf<Int>()
        val mutes = mutableListOf<Boolean>()

        override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
            chunks.collect { played += it.samples.size }
        }

        override fun setMuted(muted: Boolean) {
            mutes += muted
        }
    }
}
