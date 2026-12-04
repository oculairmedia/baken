package com.letta.mobile.feature.chat.screen

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.letta.mobile.data.chat.display.ChatTextSize
import com.letta.mobile.data.chat.display.TranscriptInput
import com.letta.mobile.ui.share.NucleusShareSheet
import com.letta.mobile.ui.share.OutgoingShareResult
import com.letta.mobile.ui.share.OutgoingShareSheet
import com.letta.mobile.ui.share.transcriptShare
import com.letta.mobile.ui.shell.sidebar.ShellChatOptionsActions
import com.letta.mobile.ui.shell.sidebar.ShellChatOptionsState
import kotlinx.coroutines.launch

/**
 * letta-mobile-zxk2n.5 (G91): the shared drawer's Chat options on Android: the display toggles
 * (kept by [SharedNavDrawerViewModel]), the text size over the chat's font scale, and Download
 * transcript through the share sheet. Auto-pin is not offered here yet (follow-up bead): Android
 * creates a new chat on its first send, outside the drawer.
 */
@Composable
internal fun rememberAndroidChatOptionsState(
    state: AgentScaffoldRuntimeState,
    drawer: SharedNavDrawerViewModel,
): ShellChatOptionsState {
    val display by drawer.displayOptions.collectAsStateWithLifecycle()
    val fontScale by state.params.viewModel.chatFontScale.collectAsStateWithLifecycle()
    val hasChat = state.conversationId != null
    return remember(display, fontScale, hasChat) {
        ShellChatOptionsState(
            display = display,
            textSize = ChatTextSize.nearest(fontScale ?: 1f),
            canDownloadTranscript = hasChat,
            offersAutoPin = false,
        )
    }
}

@Composable
internal fun rememberAndroidChatOptionsActions(
    state: AgentScaffoldRuntimeState,
    drawer: SharedNavDrawerViewModel,
): ShellChatOptionsActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheet = remember { NucleusShareSheet() }
    // Not keyed on [state]: it is rebuilt on every composition, so actions keyed on it were new each
    // time, and the workspace panel built from them was republished, recomposing the whole shell,
    // which recomposed this page again - a loop that redrew the phone on every frame at rest.
    val latest by rememberUpdatedState(state)
    return remember(drawer, context, scope, sheet) {
        ShellChatOptionsActions(
            onDisplayChange = drawer::setDisplayOptions,
            onTextSizeChange = { size -> latest.params.viewModel.setChatFontScale(size.fontScale) },
            onDownloadTranscript = { scope.launch { shareTranscript(context, sheet, transcriptOf(latest, drawer)) } },
        )
    }
}

private fun transcriptOf(state: AgentScaffoldRuntimeState, drawer: SharedNavDrawerViewModel): TranscriptInput {
    val title = state.drawerConversations.firstOrNull { it.id.value == state.conversationId }?.summary
    return TranscriptInput(
        title = title?.takeIf { it.isNotBlank() } ?: "Conversation",
        agentName = state.agentName.ifBlank { "Agent" },
        messages = state.params.viewModel.uiState.value.messages,
        options = drawer.displayOptions.value,
    )
}

/** The transcript as Markdown text through the share sheet; a toast when nothing can take it. */
internal suspend fun shareTranscript(context: Context, sheet: OutgoingShareSheet, transcript: TranscriptInput) {
    val result = sheet.share(transcriptShare(transcript, title = "Share transcript"))
    if (result != OutgoingShareResult.Shown) Toast.makeText(context, "No app can take the transcript", Toast.LENGTH_SHORT).show()
}
