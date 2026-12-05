package com.letta.mobile.data.voice.grant

import com.letta.mobile.data.model.process.ProcessId
import com.letta.mobile.data.voice.audio.device.AudioDeviceId
import kotlin.jvm.JvmInline

@JvmInline
internal value class SpokenUpdateDeviceId(val value: String)

/** Exact task, device, and headset for which spoken playback was granted. */
internal data class SpokenUpdateScope(
    val taskId: ProcessId,
    val deviceId: SpokenUpdateDeviceId,
    val headsetId: AudioDeviceId,
) {
    init {
        require(taskId.value.isNotBlank() && deviceId.value.isNotBlank() && headsetId.value.isNotBlank())
    }
}

/** Lifecycle of a single-use playback grant; it never grants microphone access. */
internal enum class SpokenUpdateGrantState {
    AVAILABLE,
    CONSUMED,
    REVOKED,
}

/** An immutable single-use grant. Persist transitions atomically before starting playback. */
internal data class SpokenUpdateGrant(
    val scope: SpokenUpdateScope,
    val state: SpokenUpdateGrantState = SpokenUpdateGrantState.AVAILABLE,
) {
    fun consume(request: SpokenUpdateScope): SpokenUpdateGrant? =
        if (state == SpokenUpdateGrantState.AVAILABLE && scope == request) {
            copy(state = SpokenUpdateGrantState.CONSUMED)
        } else {
            null
        }

    fun revoke(): SpokenUpdateGrant = copy(state = SpokenUpdateGrantState.REVOKED)
}

/** Playback can only continue while the route is the specific bound headset. */
internal enum class SpokenUpdatePlaybackDecision { CONTINUE, STOP }

/** Null, a speaker route, or a different headset must all stop playback. */
internal fun playbackDecision(
    grant: SpokenUpdateGrant,
    taskId: ProcessId,
    deviceId: SpokenUpdateDeviceId,
    connectedHeadsetId: AudioDeviceId?,
): SpokenUpdatePlaybackDecision {
    if (grant.state != SpokenUpdateGrantState.CONSUMED) return SpokenUpdatePlaybackDecision.STOP
    return if (grant.scope.matchesRoute(taskId, deviceId, connectedHeadsetId)) {
        SpokenUpdatePlaybackDecision.CONTINUE
    } else {
        SpokenUpdatePlaybackDecision.STOP
    }
}

private fun SpokenUpdateScope.matchesRoute(taskId: ProcessId, deviceId: SpokenUpdateDeviceId, headsetId: AudioDeviceId?): Boolean {
    if (this.taskId != taskId || this.deviceId != deviceId) return false
    return this.headsetId == headsetId
}
