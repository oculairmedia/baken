package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.manifest.AudioFormat
import com.letta.mobile.data.voice.backend.manifest.AudioCodec
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventShapes
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire

/** The extensions the host will use when a plugin offers them. */
internal object HostExtensions {
    private val wanted = listOf(
        "tools", "playback_feedback", "barge_in_resume", "input_control", "session_update", "end_proposals", "host_followup",
    )

    /** The extensions to name in `session.open`: wanted by the host, offered by [manifest], and (tools) needed by [request]. */
    fun negotiate(manifest: PluginManifest, request: SessionOpen): Set<String> =
        wanted.filter { manifest.extensions.offers(it) && (it != "tools" || request.tools.isNotEmpty()) }.toSet()

    /** Whether [event] may be sent on a call that negotiated [extensions]: core events always, an extension's only when named. */
    fun allows(extensions: Set<String>, event: BackendEvent): Boolean {
        val gate = BackendEventShapes.byType[event.type]?.extension ?: return event.type != BackendEventType.UNKNOWN
        return gate in extensions
    }
}

/** The one audio format the client protocol speaks in both directions: Ogg Opus, mono, at the live session rate. */
internal object ClientAudio {
    /** The format the device sends and plays. */
    val format = AudioFormat(AudioCodec.OPUS_OGG, HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ, 1)

    /** Whether one of [formats] is the client's. */
    fun offeredIn(formats: List<AudioFormat>): Boolean = formats.any { it.sameStream(format) }
}

/** How a plugin's typed error is told to the device: the host's own wire codes, never a plugin string. */
internal object BackendErrors {
    private val HOST_WIRE: Map<BackendErrorCode, String> = mapOf(
        BackendErrorCode.BUSY to HostVoiceErrorCode.BUSY.wire,
        BackendErrorCode.BACKEND_UNAVAILABLE to HostVoiceErrorCode.UPSTREAM_UNREACHABLE.wire,
        BackendErrorCode.SETUP_TIMEOUT to HostVoiceErrorCode.UPSTREAM_TIMEOUT.wire,
        BackendErrorCode.UNSUPPORTED_AUDIO_FORMAT to HostVoiceV2ErrorCode.UNSUPPORTED_CODEC.wire,
        BackendErrorCode.UNSUPPORTED_VOICE to HostVoiceErrorCode.UPSTREAM_REJECTED.wire,
        BackendErrorCode.UNSUPPORTED_LOCALE to HostVoiceErrorCode.UPSTREAM_REJECTED.wire,
        BackendErrorCode.CONTEXT_TOO_LARGE to HostVoiceErrorCode.CONTEXT_UNAVAILABLE.wire,
        BackendErrorCode.INTERNAL to HostVoiceErrorCode.INTERNAL.wire,
        BackendErrorCode.UNKNOWN to HostVoiceErrorCode.INTERNAL.wire,
        BackendErrorCode.UNSUPPORTED_CONTRACT_VERSION to HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire,
        BackendErrorCode.INVALID_SESSION_OPEN to HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire,
        BackendErrorCode.BACKEND_ERROR to HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire,
        BackendErrorCode.RESUME_UNAVAILABLE to HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire,
    )

    /** The host wire code for [code]; null for the non-fatal protocol notes, which have none. */
    fun hostWire(code: BackendErrorCode): String? = HOST_WIRE[code]

    /** The contract code the legacy adapter's wire [code] stands for, and whether a retry may succeed. */
    fun fromLegacy(code: String?): BackendErrorCode = when (code) {
        HostVoiceErrorCode.BUSY.wire -> BackendErrorCode.BUSY
        HostVoiceErrorCode.UPSTREAM_UNREACHABLE.wire -> BackendErrorCode.BACKEND_UNAVAILABLE
        HostVoiceErrorCode.UPSTREAM_TIMEOUT.wire -> BackendErrorCode.SETUP_TIMEOUT
        HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire -> BackendErrorCode.BACKEND_ERROR
        HostVoiceV2ErrorCode.UNSUPPORTED_CODEC.wire -> BackendErrorCode.UNSUPPORTED_AUDIO_FORMAT
        else -> BackendErrorCode.INTERNAL
    }

    /** Whether a call that failed with [code] may succeed when tried again. */
    fun retryable(code: BackendErrorCode): Boolean = when (code) {
        BackendErrorCode.BUSY, BackendErrorCode.BACKEND_UNAVAILABLE, BackendErrorCode.SETUP_TIMEOUT,
        BackendErrorCode.BACKEND_ERROR, BackendErrorCode.INTERNAL -> true
        else -> false
    }
}
