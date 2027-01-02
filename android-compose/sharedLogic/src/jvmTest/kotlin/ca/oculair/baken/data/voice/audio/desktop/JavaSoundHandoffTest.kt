package ca.oculair.baken.data.voice.audio.desktop

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.device.AudioDeviceSelection
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException
import java.lang.reflect.Proxy
import javax.sound.sampled.Line
import javax.sound.sampled.LineUnavailableException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JavaSoundHandoffTest {
    private val device = AudioDeviceSelection.SystemDefault

    @Test
    fun occupiedMicrophoneFailsAfterOneRetryWithoutClosingOwner() {
        val mixer = ExclusiveMixer()
        val mic = JavaSoundInputDevice(device, mixer.lookup)
        val owner = mic.open(AudioFrameFormat())
        val failure = assertFailsWith<VoiceAudioException> { mic.open(AudioFrameFormat()) }
        assertEquals(VoiceErrorCode.MICROPHONE_UNAVAILABLE, failure.code)
        assertEquals(3, mixer.opens)
        owner.release()
        mic.open(AudioFrameFormat()).release()
    }

    @Test
    fun delayedReleaseRecoversOnBothLines() {
        val mixer = ExclusiveMixer()
        val mic = JavaSoundInputDevice(device, mixer.lookup)
        val speaker = JavaSoundOutputDevice(device, lookup = mixer.lookup)
        mixer.late = true
        repeat(2) {
            mic.open(AudioFrameFormat()).release()
            speaker.open(PcmFormat(24_000)).release()
        }
        assertEquals(6, mixer.opens)
    }
}

private class ExclusiveMixer {
    var opens = 0
    var late = false
    private val held = mutableSetOf<Class<*>>()
    private val closing = mutableSetOf<Class<*>>()

    val lookup: LineLookup = { _, info ->
        val kind = info.lineClass
        var owner = false
        Proxy.newProxyInstance(kind.classLoader, arrayOf(kind)) { _, method, _ ->
            when (method.name) {
                "open" -> {
                    opens++
                    if (closing.remove(kind) || !held.add(kind)) throw LineUnavailableException()
                    owner = true
                }
                "close" -> if (owner) {
                    held.remove(kind)
                    if (late) closing.add(kind)
                }
                "start" -> Unit
                else -> error(method.name)
            }
            null
        } as Line
    }
}
