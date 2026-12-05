package com.letta.mobile.data.voice.grant

/** Exact task, device, and headset for which spoken playback was granted. */
internal data class SpokenUpdateScope(
    val taskId: String,
    val deviceId: String,
    val headsetId: String,
) {
    init {
        require(taskId.isNotBlank() && deviceId.isNotBlank() && headsetId.isNotBlank())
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
    taskId: String,
    deviceId: String,
    connectedHeadsetId: String?,
): SpokenUpdatePlaybackDecision {
    if (grant.state != SpokenUpdateGrantState.CONSUMED) return SpokenUpdatePlaybackDecision.STOP
    return if (grant.scope.matchesRoute(taskId, deviceId, connectedHeadsetId)) {
        SpokenUpdatePlaybackDecision.CONTINUE
    } else {
        SpokenUpdatePlaybackDecision.STOP
    }
}

private fun SpokenUpdateScope.matchesRoute(taskId: String, deviceId: String, headsetId: String?): Boolean {
    if (this.taskId != taskId || this.deviceId != deviceId) return false
    return this.headsetId == headsetId
}
