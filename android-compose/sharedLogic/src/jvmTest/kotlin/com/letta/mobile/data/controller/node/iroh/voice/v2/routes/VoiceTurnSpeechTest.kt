package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.synthesis.VoiceTurnSpeech

import com.letta.mobile.data.controller.node.iroh.voice.InMemoryVoiceKeyStore
import com.letta.mobile.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import com.letta.mobile.data.controller.node.iroh.voice.StoredVoiceSetup
import com.letta.mobile.data.controller.node.iroh.voice.VoiceContractHarness
import com.letta.mobile.data.controller.node.iroh.voice.VoiceCores
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupState
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupStore
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceSpeechCall
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceSpeechUpstream
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceTranscriptionCall
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceUpstreamTarget
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.HostVoiceGrants
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class VoiceTurnSpeechTest {
    @Test
    fun realWaveDecoderEmitsOneFormatAndCumulativePositionsAcrossSegments(): Unit = runBlocking {
        val upstream = ScriptedSpeech(listOf(shortArrayOf(1, -2), shortArrayOf(3, 4, 5)))
        val speech = VoiceTurnSpeech(store(), upstream, VoiceCores(files = null))
        val state = VoiceTurnSpeech.State()
        val frames = mutableListOf<JsonObject>()

        speech.speak(AgentId("agent-a"), 0, "First.", state, frames::add)
        speech.speak(AgentId("agent-a"), 1, "Second.", state, frames::add)

        assertEquals(listOf("speech_format", "speech_audio", "speech_audio"), frames.map(::event))
        assertEquals(listOf(0L, 2L), frames.filter { event(it) == "speech_audio" }.map {
            it.getValue("sample_position").jsonPrimitive.content.toLong()
        })
        assertEquals(listOf(0, 1), frames.filter { event(it) == "speech_audio" }.map {
            it.getValue("segment").jsonPrimitive.content.toInt()
        })
        assertEquals(5L, state.samples)
        assertEquals(shortArrayOf(1, -2).toList(), decode(frames[1]).toList())
        assertEquals(shortArrayOf(3, 4, 5).toList(), decode(frames[2]).toList())
    }

    @Test
    fun changedFormatAndTruncatedWaveAreRejected(): Unit = runBlocking {
        val changed = VoiceTurnSpeech(store(), ScriptedSpeech(listOf(shortArrayOf(1)), rate = 16_000), VoiceCores(files = null))
        val state = VoiceTurnSpeech.State().also { it.format = 24_000 to 1 }
        assertEquals("voice.upstream_bad_response", assertFailsWith<VoiceTurnSpeech.Failure> {
            changed.speak(AgentId("agent-a"), 0, "Text.", state) {}
        }.wire)

        val truncated = VoiceTurnSpeech(store(), ScriptedSpeech(listOf(shortArrayOf(1)), declaredBytes = 100), VoiceCores(files = null))
        assertEquals("voice.upstream_bad_response", assertFailsWith<VoiceTurnSpeech.Failure> {
            truncated.speak(AgentId("agent-a"), 0, "Text.", VoiceTurnSpeech.State()) {}
        }.wire)
    }

    private fun store() = VoiceSetupStore(
        InMemoryVoiceSetupPersistence(VoiceSetupState(1, StoredVoiceSetup(
            "https://speech.example", speechModel = "tts", voice = "voice",
            grants = HostVoiceGrants(textForSynthesis = true),
        ))),
        InMemoryVoiceKeyStore(),
        { 1L },
    )

    private fun event(frame: JsonObject) = frame.getValue("event").jsonPrimitive.content

    private fun decode(frame: JsonObject): ShortArray {
        val bytes = Base64.decode(frame.getValue("pcm").jsonPrimitive.content)
        return ShortArray(bytes.size / 2) { index ->
            val low = bytes[index * 2].toInt() and 0xff
            val high = bytes[index * 2 + 1].toInt()
            ((high shl 8) or low).toShort()
        }
    }

    private class ScriptedSpeech(
        private val clips: List<ShortArray>,
        private val rate: Int = 24_000,
        private val declaredBytes: Long? = null,
    ) : VoiceSpeechUpstream {
        private var index = 0

        override suspend fun speech(target: VoiceUpstreamTarget, request: VoiceSpeechCall, onBytes: suspend (ByteArray) -> Unit) {
            val samples = clips[index++]
            val pcm = ByteArray(samples.size * 2)
            samples.forEachIndexed { sampleIndex, sample ->
                pcm[sampleIndex * 2] = sample.toByte()
                pcm[sampleIndex * 2 + 1] = (sample.toInt() shr 8).toByte()
            }
            val declared = declaredBytes ?: pcm.size.toLong()
            val wave = VoiceContractHarness.wavHeader(rate, 1, declared) + pcm
            onBytes(wave.copyOfRange(0, 17))
            onBytes(wave.copyOfRange(17, wave.size))
        }

        override suspend fun models(target: VoiceUpstreamTarget) = error("unused")
        override suspend fun voices(target: VoiceUpstreamTarget): List<String>? = error("unused")
        override suspend fun transcribe(target: VoiceUpstreamTarget, request: VoiceTranscriptionCall) = error("unused")
        override fun close() = Unit
    }
}
