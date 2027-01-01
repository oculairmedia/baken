package ca.oculair.baken.ui.chat.surface

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import ca.oculair.baken.data.chat.projection.ChatMessageListChange
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.theme.LocalDecorationActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration.Companion.milliseconds

/**
 * Collects one of the port's flows for the page.
 *
 * Android collects with the host lifecycle (collectAsStateWithLifecycle), so a backgrounded app
 * stops subscribing and the owner's WhileSubscribed flows can stop. Desktop and web collect for as
 * long as the page is composed: a desktop window has no background state to honour, and
 * collectAsStateWithLifecycle would move collection onto Dispatchers.Main, which the JVM test
 * hosts do not install.
 */
@Composable
internal expect fun <T> StateFlow<T>.collectForChatSurface(): State<T>

/** Only the view is paced. Run events, sounds and attention keep their original subscriptions. */
@Composable
internal fun StateFlow<ChatUiState>.collectTranscript(): State<ChatUiState> {
    if (LocalDecorationActive.current) return collectForChatSurface()
    val source = this
    return produceState(source.value, source) {
        var flush: Job? = null
        source.collect { next ->
            if (!next.isStreaming || next.conversationState != value.conversationState || next.pendingTools != value.pendingTools) {
                flush?.cancel()
                value = next.copy(messageListChange = ChatMessageListChange.Full)
            } else if (flush?.isActive != true) {
                // Read the newest snapshot, not a tail delta relative to a skipped predecessor.
                flush = launch {
                    delay(250.milliseconds)
                    value = source.value.copy(messageListChange = ChatMessageListChange.Full)
                }
            }
        }
    }
}
