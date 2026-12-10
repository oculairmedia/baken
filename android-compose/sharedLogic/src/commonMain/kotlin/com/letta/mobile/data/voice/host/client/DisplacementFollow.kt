package com.letta.mobile.data.voice.host.client

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Follows the host's word that another device took the voice selection from this one, for a controller that has a host to ask
 * ([shared]; none means nothing to follow). Each confirmed displacement reaches [launch]'s callback with the stamp that was read
 * before the host was asked.
 */
internal class DisplacementFollow(
    private val shared: SharedVoiceSetup?,
    private val scope: CoroutineScope,
    private val context: CoroutineContext,
) {
    /** Starts following; [stamp] names the running session, and [onDisplaced] hears each confirmed displacement. Null job: no host. */
    fun launch(stamp: () -> Long, onDisplaced: (Long) -> Unit): Job? =
        shared?.let { host -> scope.launch(context) { host.displacements(stamp).collect(onDisplaced) } }
}
