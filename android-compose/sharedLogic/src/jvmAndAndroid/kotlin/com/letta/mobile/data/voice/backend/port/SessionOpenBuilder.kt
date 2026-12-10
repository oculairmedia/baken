package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.manifest.BargeInMode
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.manifest.TurnTaking
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.Opening
import com.letta.mobile.data.voice.backend.wire.OpeningKind

/**
 * Assembles `session.open` from the host's [SessionOpen] against a plugin's [manifest]. It refuses, with the contract's typed
 * code, what the plugin cannot take, instead of sending an open the plugin would reject or silently degrade:
 * no persona, no usable client audio format, a turn-taking or barge-in mode this host cannot serve, a seeded opening
 * the plugin does not take.
 */
internal class SessionOpenBuilder(private val manifest: PluginManifest, private val extensions: Set<String>) {
    fun build(request: SessionOpen): BackendEvent {
        val persona = request.persona ?: throw BackendFailure(BackendErrorCode.INVALID_SESSION_OPEN)
        refuseWhatTheHostCannotServe(request)
        return BackendEvent(
            type = BackendEventType.SESSION_OPEN,
            manifestRevision = request.budgetedRevision ?: manifest.revision,
            binding = request.binding,
            agent = request.agent,
            persona = persona,
            context = request.context,
            audioIn = ClientAudio.format,
            audioOut = ClientAudio.format,
            turnTaking = manifest.turnTaking,
            bargeIn = manifest.bargeIn,
            opening = request.opening?.let { Opening(OpeningKind.REPLY_TO_USER_TEXT, it) },
            extensions = extensions.toList(),
            tools = request.tools.takeIf { "tools" in extensions },
        )
    }

    private fun refuseWhatTheHostCannotServe(request: SessionOpen) {
        refusal(request)?.let { throw BackendFailure(it) }
    }

    private fun refusal(request: SessionOpen): BackendErrorCode? = when {
        !ClientAudio.offeredIn(manifest.audioIn.formats) || !ClientAudio.offeredIn(manifest.audioOut.formats) ->
            BackendErrorCode.UNSUPPORTED_AUDIO_FORMAT
        // The host has no voice activity detector of its own and no host-side cancel decision: native turn-taking and barge-in only.
        manifest.turnTaking != TurnTaking.NATIVE || manifest.bargeIn != BargeInMode.NATIVE -> BackendErrorCode.CAPABILITY_NOT_SUPPORTED
        request.opening != null && manifest.extensions.inputControl?.seededOpening != true -> BackendErrorCode.CAPABILITY_NOT_SUPPORTED
        else -> null
    }
}
