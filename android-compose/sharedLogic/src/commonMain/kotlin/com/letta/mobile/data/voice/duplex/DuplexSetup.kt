package com.letta.mobile.data.voice.duplex

import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.takeFrom
import kotlin.jvm.JvmInline

/** Which voice engine voice mode uses. */
enum class VoiceEngineMode {
    /** Speech to text, the agent, text to speech: the default, and the fallback of every other mode. */
    CASCADE,

    /** Alba, a full-duplex speech model; experimental. Falls back to the cascade when unavailable. */
    ALBA_DUPLEX,
}

/** The address of an Alba duplex server's call endpoint (`ws`/`wss`), with any fixed query (the voice). */
@JvmInline
value class DuplexEndpointUrl(
    /** The address. */
    val value: String,
) {
    /** Whether it is a usable `ws://` or `wss://` address. */
    val valid: Boolean
        get() = runCatching {
            val url = URLBuilder().takeFrom(value.trim())
            (url.protocol == URLProtocol.WS || url.protocol == URLProtocol.WSS) && url.host.isNotBlank()
        }.getOrDefault(false)

    /**
     * The address of one call: this endpoint with `text_prompt` set to [prompt], `delegate=client` (the
     * client answers lookups through the agent) and the Alba voice unless the endpoint names one.
     */
    fun forCall(prompt: String): String {
        val url = URLBuilder().takeFrom(value.trim())
        url.parameters.remove("text_prompt")
        url.parameters.remove("delegate")
        if (url.parameters["voice_prompt"] == null) url.parameters.append("voice_prompt", DEFAULT_VOICE)
        url.parameters.append("text_prompt", prompt)
        url.parameters.append("delegate", "client")
        return url.buildString()
    }

    /** Defaults. */
    companion object {
        /** The voice sample the server serves Alba from. */
        const val DEFAULT_VOICE: String = "alba.wav"

        /** The tailnet server Alba runs on. */
        val DEFAULT: DuplexEndpointUrl = DuplexEndpointUrl("wss://privdockge.tail0a0e5.ts.net:8443/api/chat?voice_prompt=alba.wav")
    }
}

/** The person's choice of voice engine, as stored. */
data class DuplexSetup(
    /** The engine; the cascade unless they opted in. */
    val mode: VoiceEngineMode = VoiceEngineMode.CASCADE,
    /** Where the Alba server is. */
    val url: DuplexEndpointUrl = DuplexEndpointUrl.DEFAULT,
) {
    /** Whether sessions should try Alba first. */
    val duplex: Boolean get() = mode == VoiceEngineMode.ALBA_DUPLEX && url.valid
}
