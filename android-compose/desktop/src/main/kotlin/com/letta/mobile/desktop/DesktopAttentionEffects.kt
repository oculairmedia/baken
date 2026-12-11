package com.letta.mobile.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import com.letta.mobile.data.chat.projection.endsWithVoiceCallAcknowledgement
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.notify.AttentionCopy
import com.letta.mobile.data.notify.AttentionDecision
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.notify.AttentionGate
import com.letta.mobile.data.notify.AttentionPrefsRepository
import com.letta.mobile.data.chat.voicecall.filing.VoiceCallFilings
import com.letta.mobile.data.notify.ApprovalAttentionMonitor
import com.letta.mobile.data.presence.ConversationRunState
import com.letta.mobile.desktop.chat.DesktopChatController
import com.letta.mobile.ui.launcher.DesktopLauncherIntegration
import com.letta.mobile.ui.notify.DesktopNotifications
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.taskbarprogress.tao.NucleusTaskbarProgress
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * letta-mobile-bzvro.27 (F27): what the desktop's attention notifications read. [runs] is the
 * window's run registry, [prefs] the person's mutes, and the lookups name agents and conversations.
 */
internal data class DesktopAttentionBindings(
    val runs: StateFlow<Map<String, ConversationRunState>>,
    val prefs: AttentionPrefsRepository,
    val agentNameFor: (agentId: String) -> String?,
    val agentIdForConversation: (conversationId: String) -> String?,
    /** Whether the conversation's newest turn only filed a live voice call (its acknowledgement is hidden, never toasted). */
    val filesVoiceCall: (conversationId: String) -> Boolean,
)

/**
 * One window's attention policy: the shared [AttentionGate] with "the window has focus" as the
 * person looking. Approval toasts and the finished-reply toast both ask it, so a muted agent is
 * silent on both.
 */
internal class DesktopAttention(val bindings: DesktopAttentionBindings, val window: NucleusWindow) {
    val gate = AttentionGate(prefs = { bindings.prefs.prefs.value }, focus = { window.isFocused })
    private val finishedTurns = AtomicLong()

    /** Whether the finished-reply toast for [conversationId] may post. */
    fun allowsTurnDone(conversationId: String?): Boolean {
        val agentId = conversationId?.let(bindings.agentIdForConversation) ?: return true
        val event = AttentionEvent.TurnDone(
            agentId, conversationId, finishedTurns.incrementAndGet().toString(), bindings.filesVoiceCall(conversationId),
        )
        return gate.decide(event) is AttentionDecision.Post
    }
}

/** Whether [conversationId]'s newest turn only filed a voice call: noted while it was in view, else read from its messages. */
internal fun DesktopChatController.filesVoiceCall(conversationId: String, filings: VoiceCallFilings): Boolean =
    filings.consume(ConversationId(conversationId)) || endsWithVoiceCallAcknowledgement(replyMessages(conversationId).orEmpty())

@Composable
internal fun rememberDesktopAttention(bindings: DesktopAttentionBindings, window: NucleusWindow): DesktopAttention =
    remember(bindings, window) { DesktopAttention(bindings, window) }

/**
 * Posts a toast for each approval the gate lets through; clicking it (or Open) raises the window
 * on that conversation. The taskbar attention and badge clear on focus like the finished toast's.
 */
@Composable
internal fun ApprovalAttentionEffect(
    attention: DesktopAttention,
    notifications: DesktopNotifications,
    launcher: DesktopLauncherIntegration,
    onOpen: (String) -> Unit,
) {
    val open by rememberUpdatedState(onOpen)
    LaunchedEffect(attention, notifications, launcher) {
        ApprovalAttentionMonitor(attention.gate).watch(attention.bindings.runs) { event ->
            withContext(Dispatchers.IO) {
                notifications.sendNotice(
                    title = AttentionCopy.approvalTitle(attention.bindings.agentNameFor(event.agentId)),
                    message = AttentionCopy.approvalBody(event),
                    onActivated = { open(event.conversationId) },
                    actionLabel = AttentionCopy.OPEN_ACTION,
                )
            }
            if (!attention.window.isFocused) {
                NucleusTaskbarProgress.requestAttention(attention.window)
                launcher.showAttention()
            }
        }
    }
}
