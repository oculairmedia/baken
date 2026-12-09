package com.letta.mobile.data.voice.loop

import com.letta.mobile.data.voice.VoiceErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/** Follows a loop's states for a session that may lose the host's voice device to another device. */
internal object HostDeviceFollow {
    /**
     * Hands each state of [loop] to [publish] (collected in [scope]); when the loop takes part in the host's device selection
     * ([usesHostDevice]) and the host refused it for another device's, [leave] is called, so a device that missed the push
     * leaves the session instead of repeating the refusal with the microphone open.
     */
    fun launch(
        loop: VoiceLoop,
        scope: CoroutineScope,
        usesHostDevice: Boolean,
        publish: (VoiceLoopState) -> Unit,
        leave: () -> Unit,
    ): Job = scope.launch {
        loop.state.onEach(publish).filter { refused(it, usesHostDevice) }.collect { leave() }
    }

    private fun refused(state: VoiceLoopState, usesHostDevice: Boolean): Boolean =
        usesHostDevice && listOf(state.turnFailure, state.failure).any { it?.code == VoiceErrorCode.DEVICE_NOT_SELECTED }
}
