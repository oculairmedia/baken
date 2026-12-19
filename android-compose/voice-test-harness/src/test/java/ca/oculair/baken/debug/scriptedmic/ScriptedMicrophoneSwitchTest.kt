package ca.oculair.baken.debug.scriptedmic

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.SamplePosition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@Tag("integration")
class ScriptedMicrophoneSwitchTest {
    private lateinit var context: Context
    private lateinit var arming: ScriptedMicrophoneArming
    private val format = AudioFrameFormat(sampleRateHz = 24_000, channels = 1, frameSamples = 4)
    private val clipSamples = shortArrayOf(5, 6, 7, 8, 9)

    private val device = object : AudioFrameSource {
        override val format = this@ScriptedMicrophoneSwitchTest.format
        override val echoCancelled = true
        override fun frames(): Flow<AudioFrame> = flowOf(AudioFrame(ShortArray(4) { -1 }, SamplePosition(0)))
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        arming = ScriptedMicrophoneArming(context)
        arming.disarm()
    }

    @After
    fun tearDown() {
        arming.disarm()
    }

    private fun receive(vararg extras: Pair<String, Any>) {
        val intent = Intent("scripted-mic")
        extras.forEach { (key, value) ->
            if (value is Boolean) intent.putExtra(key, value) else intent.putExtra(key, value as String)
        }
        // The receiver does its work on its own thread (goAsync); the same handler is exercised directly here.
        ScriptedMicrophoneReceiver().handle(context, intent)
    }

    private fun armed() = ArmedMicrophone(arming, device, clips = { name ->
        if (name == "capital-of-france") PcmClip(24_000, clipSamples) else null
    })

    @Test
    fun anUnarmedMicrophoneIsTheDeviceMicrophone() = runTest {
        assertEquals(listOf(-1, -1, -1, -1), armed().frames().take(1).toList().single().samples.map { it.toInt() })
    }

    @Test
    fun anArmedNameIsClaimedOnceSoOnlyTheNextCallPlaysIt() = runTest {
        receive("clip" to "capital-of-france")

        assertEquals(listOf(5, 6, 7, 8), armed().frames().take(1).toList().single().samples.map { it.toInt() })
        assertNull("one-shot: the switch is off again", arming.claim())
        assertEquals(listOf(-1, -1, -1, -1), armed().frames().take(1).toList().single().samples.map { it.toInt() })
    }

    @Test
    fun theScriptedMicrophoneTakesTheDeviceMicrophonesFormatAndEchoSetting() {
        val microphone = armed()

        assertEquals(format, microphone.format)
        assertEquals(true, microphone.echoCancelled)
    }

    @Test
    fun aNameThatIsNotBundledIsRefusedAndArmsNothing() {
        listOf("nope", "../../data/x", "file:///sdcard/a.wav", "").forEach { name -> receive("clip" to name) }
        receive()

        assertNull(arming.claim())
    }

    @Test
    fun aRefusedNameDoesNotDisturbAnArmedClip() {
        receive("clip" to "code-word-from-chat")
        receive("clip" to "nope")

        assertEquals("code-word-from-chat", arming.claim())
    }

    @Test
    fun disarmClearsWhatWasArmed() {
        receive("clip" to "ocean-then-stop")
        receive("disarm" to true)

        assertNull(arming.claim())
    }

    @Test
    fun aBundledNameThatCannotBeReadFallsBackToTheDeviceMicrophone() = runTest {
        receive("clip" to "ocean-then-stop")

        assertEquals(listOf(-1, -1, -1, -1), armed().frames().take(1).toList().single().samples.map { it.toInt() })
    }
}
