package ca.oculair.baken.web.chat

import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.session.memoryChat
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.web.clientstore.TabSentReceipts
import kotlinx.coroutines.plus
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.data.timeline.TimelineSyncEvent
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Releases the graph once the first messages are shown, or when loading them ends in any other way. */
internal class OpeningHistory(
    private val history: TimelineChatSession,
    private val settled: () -> Unit,
) : TimelineChatSession by history {

    override suspend fun hydrate() {
        try {
            coroutineScope {
                // Loading goes on after the messages are there (it looks for lost tool results); the lists need not wait.
                val shown = launch(start = CoroutineStart.UNDISPATCHED) {
                    history.events.first { it is TimelineSyncEvent.Hydrated }
                    settled()
                }
                history.hydrate()
                shown.cancel()
            }
        } finally {
            settled()
        }
    }

    companion object {
        /** Acquire before chip construction, but only for a port that has a page lifetime. */
        fun <T> open(binding: WebChatBinding, scope: CoroutineScope, construct: (() -> Unit) -> T): T {
            val owner = scope.coroutineContext.job
            val release = binding.beginHistory()
            val cleanup = owner.invokeOnCompletion { release() }
            val settle = { cleanup.dispose(); release() }
            return runCatching { construct(settle) }.onFailure { settle() }.getOrThrow()
        }
    }

    internal class WebChatHistory(binding: WebChatBinding, scope: CoroutineScope) {
        val lifetime = SupervisorJob(scope.coroutineContext.job)
        internal val presentation = MutableStateFlow<CanonicalTimelinePresentation?>(null)
        val history = memoryChat(
            binding.coordinator,
            TimelineScope("web-app-server", binding.target.conversationId, binding.target.agentId),
            scope + lifetime,
            presentation,
            receipts = TabSentReceipts,
        )

        fun withPaging(flow: StateFlow<ChatSurfaceCapabilities>, scope: CoroutineScope) =
            flow.map { it.copy(pagedHistory = true) }
                .stateIn(scope, SharingStarted.WhileSubscribed(5_000), flow.value.copy(pagedHistory = true))
    }
}
