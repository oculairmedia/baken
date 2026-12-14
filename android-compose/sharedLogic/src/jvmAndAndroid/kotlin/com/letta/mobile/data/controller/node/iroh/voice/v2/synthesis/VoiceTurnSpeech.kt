package com.letta.mobile.data.controller.node.iroh.voice.v2.synthesis

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AgentMemoryBlocks

import com.letta.mobile.data.controller.node.iroh.voice.StoredVoiceSetup
import com.letta.mobile.data.controller.node.iroh.voice.VoiceCores
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupStore
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceSpeechCall
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceSpeechUpstream
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.audio.pcm.WavStreamDecoder
import com.letta.mobile.data.voice.host.HOST_SPEECH_SAMPLE_FORMAT
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class VoiceTurnServices(val memory: AgentMemoryBlocks?, val speech: VoiceTurnSpeech?)

internal class VoiceTurnSpeech(
    private val store: VoiceSetupStore,
    private val upstream: VoiceSpeechUpstream,
    private val cores: VoiceCores,
) {
    suspend fun speak(
        agent: AgentId,
        segment: Int,
        text: String,
        state: State,
        emit: suspend (kotlinx.serialization.json.JsonObject) -> Unit,
    ) {
        val snapshot = authorizedSetup()
        val request = call(snapshot.setup, text, cores.coreOf(agent)?.description)
        val before = state.samples
        val frames = Frames(segment, state, emit)
        try {
            upstream.speech(snapshot.target, request) { frames.push(it) }
        } catch (failure: com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceUpstreamFailure) {
            throw Failure(failure.code.wire, failure)
        }
        if (!frames.complete || state.samples == before) throw Failure(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire)
    }

    private suspend fun authorizedSetup(): com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupSnapshot {
        val snapshot = store.snapshot() ?: throw Failure(HostVoiceErrorCode.NOT_CONFIGURED.wire)
        if (!snapshot.setup.grants.textForSynthesis) throw Failure(HostVoiceErrorCode.CONSENT_REQUIRED.wire)
        return snapshot
    }

    internal class State {
        var format: Pair<Int, Int>? = null
        var samples = 0L
    }

    private fun call(setup: StoredVoiceSetup, text: String, core: String?): VoiceSpeechCall {
        val model = setup.speechModel ?: throw Failure(HostVoiceErrorCode.NOT_CONFIGURED.wire)
        val voice = setup.voice ?: throw Failure(HostVoiceErrorCode.NOT_CONFIGURED.wire)
        return VoiceSpeechCall(text, model, voice, core)
    }

    internal class Failure(val wire: String, cause: Throwable? = null) : Exception(wire, cause)

    private class Frames(
        private val segment: Int,
        private val state: State,
        private val emit: suspend (kotlinx.serialization.json.JsonObject) -> Unit,
    ) {
        private val decoder = WavStreamDecoder()
        val complete: Boolean get() = decoder.complete

        suspend fun push(bytes: ByteArray) {
            val chunk = try {
                decoder.push(bytes)
            } catch (failure: VoiceAudioException) {
                throw Failure(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire, failure)
            }
            val format = decoder.format
            if (format != null) {
                val current = format.sampleRateHz to format.channels
                if (state.format == null) {
                    emit(buildJsonObject {
                        put("event", "speech_format")
                        put("sample_rate_hz", format.sampleRateHz)
                        put("channels", format.channels)
                        put("sample_format", HOST_SPEECH_SAMPLE_FORMAT)
                    })
                    state.format = current
                } else if (state.format != current) {
                    throw Failure(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire)
                }
            }
            chunk?.let { pcm ->
                val frameBytes = pcm.format.channels * BYTES_PER_SAMPLE
                val perFrame = MAX_AUDIO_BYTES / frameBytes * frameBytes
                val bytesOut = ByteArray(pcm.samples.size * BYTES_PER_SAMPLE)
                pcm.samples.forEachIndexed { index, sample ->
                    bytesOut[index * BYTES_PER_SAMPLE] = (sample.toInt() and BYTE_MASK).toByte()
                    bytesOut[index * BYTES_PER_SAMPLE + 1] = (sample.toInt() shr BITS_PER_BYTE).toByte()
                }
                var offset = 0
                while (offset < bytesOut.size) {
                    val end = minOf(offset + perFrame, bytesOut.size)
                    emit(buildJsonObject {
                        put("event", "speech_audio")
                        put("segment", segment)
                        put("sample_position", state.samples)
                        put("pcm", Base64.encode(bytesOut, offset, end))
                    })
                    state.samples += (end - offset) / frameBytes
                    offset = end
                }
            }
        }

        private companion object {
            const val MAX_AUDIO_BYTES = 64 * 1024
            const val BYTES_PER_SAMPLE = 2
            const val BYTE_MASK = 0xFF
            const val BITS_PER_BYTE = 8
        }
    }
}
