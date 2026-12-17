package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.voice.backend.port.BackendCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Red-first stub: the follow-ups of a live call are not sent yet. */
internal class LiveFollowUps(
    private val backend: BackendCall,
    private val agent: AgentId,
    private val conversation: ConversationId,
    private val frames: Flow<AppServerReceivedFrame>,
    private val mayRead: () -> Boolean,
    private val settle: Duration = SETTLE,
) {
    fun start(scope: CoroutineScope) = Unit

    fun stop() = Unit

    companion object {
        val SETTLE = 3.seconds
    }
}
