package com.letta.mobile.data.voice.loop

import com.letta.mobile.data.voice.VoiceErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * How a session follows its loop's states when it may lose the host's voice device to another device: each state goes to
 * [publish]; when the loop takes part in the host's device selection ([usesHostDevice]) and the host refused it for another
 * device's, [leave] is called, so a device that missed the push leaves the session instead of repeating the refusal with the
 * microphone open.
 */
internal class HostDeviceFollow(
    private val usesHostDevice: Boolean,
    private val publish: (VoiceLoopState) -> Unit,
    private val leave: () -> Unit,
) {
    /** Follows [loop]'s states in [scope] until it is cancelled. */
    fun launch(scope: CoroutineScope, loop: VoiceLoop): Job = scope.launch {
        loop.state.onEach(publish).filter(::refused).collect { leave() }
    }

    private fun refused(state: VoiceLoopState): Boolean =
        usesHostDevice && listOf(state.turnFailure, state.failure).any { it?.code == VoiceErrorCode.DEVICE_NOT_SELECTED }
}
