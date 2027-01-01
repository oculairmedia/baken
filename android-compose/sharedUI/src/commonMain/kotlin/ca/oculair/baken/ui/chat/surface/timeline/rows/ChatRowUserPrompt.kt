package ca.oculair.baken.ui.chat.surface.timeline.rows

import ca.oculair.baken.ui.chat.render.rememberFixtureDrawTrace
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import ca.oculair.baken.ui.scroll.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.rows_collapse_prompt
import ca.oculair.baken.sharedui.resources.rows_copy_message
import ca.oculair.baken.sharedui.resources.rows_expand_prompt
import ca.oculair.baken.sharedui.resources.rows_message_actions
import ca.oculair.baken.sharedui.resources.rows_includes_agent
import ca.oculair.baken.sharedui.resources.rows_role_inter_agent
import ca.oculair.baken.sharedui.resources.rows_role_not_sent
import ca.oculair.baken.sharedui.resources.rows_role_you
import ca.oculair.baken.ui.chat.branch.MessageMenuPopup
import ca.oculair.baken.ui.chat.branch.asMessageMenuActions
import ca.oculair.baken.ui.chat.branch.onSecondaryClick
import ca.oculair.baken.ui.chat.branch.rememberMessageMenu
import ca.oculair.baken.ui.chat.surface.sendflight.rememberSendFlightTarget
import ca.oculair.baken.ui.common.GroupPosition
import ca.oculair.baken.ui.components.disclosure.DisclosureButton
import ca.oculair.baken.ui.components.line.DefaultDisclosureLabels
import ca.oculair.baken.ui.components.line.LineDisclosure
import ca.oculair.baken.ui.components.line.LineDisclosureLabels
import ca.oculair.baken.ui.haptics.LettaHapticCue
import ca.oculair.baken.ui.haptics.LocalHaptics
import ca.oculair.baken.ui.theme.ChatBubbleShapes
import ca.oculair.baken.ui.theme.ChatRowAlpha
import ca.oculair.baken.ui.theme.ChatRowDimens
import ca.oculair.baken.ui.theme.ChatRowSpacing
import ca.oculair.baken.ui.theme.ChatRowType
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.lettaUserBubble
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Expand/collapse and overflow state for one prompt bubble. */
@Stable
private class PromptCardState {
    var expanded by mutableStateOf(false)
    var overflowed by mutableStateOf(false)
    val canToggle: Boolean get() = overflowed || expanded
}

/**
 * The bubble's look: the user's own colours and "You", or the inter-agent tint and "Inter-agent"
 * when another agent sent it; and the bubble's shape.
 */
private data class PromptBubbleStyle(
    val container: Color,
    val content: Color,
    val label: Color,
    val role: StringResource,
    val shape: Shape,
    /** The role label heads only the first bubble of a run of the user's own (legacy groupPosition). */
    val showsRole: Boolean = true,
)

@Composable
private fun promptBubbleStyle(interAgent: Boolean, grouping: PromptGrouping): PromptBubbleStyle {
    val scheme = MaterialTheme.colorScheme
    val shape = ChatBubbleShapes.user(continues = grouping.continues)
    val style = if (interAgent) {
        PromptBubbleStyle(
            container = scheme.tertiaryContainer,
            content = scheme.onTertiaryContainer,
            label = scheme.onTertiaryContainer.copy(alpha = ChatRowAlpha.interAgentLabel),
            role = Res.string.rows_role_inter_agent,
            shape = shape,
        )
    } else {
        PromptBubbleStyle(
            container = lettaUserBubble(scheme),
            content = scheme.onSurface,
            label = scheme.onSurface.copy(alpha = ChatRowAlpha.userRoleLabel),
            role = Res.string.rows_role_you,
            shape = shape,
        )
    }
    return style.copy(showsRole = grouping.leads)
}

/**
 * Where a prompt sits in a run of the user's own bubbles (the legacy
 * MessageBubbleShape groupPosition): one that the next bubble continues tightens its bottom-end
 * corner; only the first (or a lone one) carries the role label.
 */
internal data class PromptGrouping(val leads: Boolean, val continues: Boolean) {
    companion object {
        val Alone = PromptGrouping(leads = true, continues = false)

        fun of(position: GroupPosition): PromptGrouping = PromptGrouping(
            leads = position == GroupPosition.First || position == GroupPosition.None,
            continues = position == GroupPosition.First || position == GroupPosition.Middle,
        )
    }
}

/**
 * The user's prompt as the Android timeline draws it (feature-chat
 * ChatMessageItem + MessageBubbleSurface): an end-aligned neutral bubble (lettaUserBubble), at most 88%
 * of the column and sized to its text, with a tight top-end corner and a "You" label. Another
 * agent's message reads "Inter-agent" in the tertiary tint, its provenance (sender -> recipient,
 * expandable to its metadata) the bubble's header line, inside it.
 *
 * Kept from the shared prompt card: a long prompt clamps to three lines with an expand chevron,
 * a long press (or a right-click) opens the message actions (edit, rerun, fork, copy), a
 * failed send reads "You · Not sent", and where a pointer can hover a copy action shows beside
 * the bubble.
 */
@Composable
internal fun UserPromptRow(
    message: UiMessage,
    context: ChatRowContext,
    callbacks: ChatRowCallbacks,
    grouping: PromptGrouping = PromptGrouping.Alone,
) {
    val state = remember(message.id) { PromptCardState() }
    val capabilities = context.capabilities
    val menuActions = remember(callbacks.actions) { callbacks.actions.asMessageMenuActions() }
    val menu = rememberMessageMenu(message, capabilities, menuActions)
    val openMenu = menu.openMenu
    val hoverSource = remember(message.id) { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val interAgent = message.agentMessageProvenance != null
    val style = promptBubbleStyle(interAgent, grouping)
    Column(
        modifier = Modifier.fillMaxWidth().hoverable(hoverSource),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val bubbleMaxWidth = maxWidth * ChatRowSpacing.bubbleMaxWidthFraction
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (message.content.isNotBlank()) {
                    CopyIconButton(
                        CopyAction(
                            text = message.content,
                            contentDescription = stringResource(Res.string.rows_copy_message),
                            emphasized = false,
                            visible = hovered,
                        ),
                    )
                }
                Box {
                    PromptBubbleSurface(
                        style = style,
                        modifier = Modifier
                            .widthIn(max = bubbleMaxWidth)
                            // By the otid, as the list keys the row: the server's ack swaps the
                            // optimistic id mid-flight, and the row must keep its claim.
                            .then(rememberSendFlightTarget(message.sendFlightKey(), message.content))
                            .then(rememberFixtureDrawTrace(message.content, "baken-perf-", message.sendFlightKey(), "echoDrawn"))
                            .testTag(ChatRowTestTags.USER_PROMPT)
                            .clip(style.shape)
                            .promptBubbleClicks(state, openMenu)
                            // letta-mobile-7mys7: a pointer opens the same actions with a right-click.
                            .onSecondaryClick(openMenu),
                    ) {
                        PromptBody(message, state, style, callbacks)
                        PromptExpandToggle(state)
                    }
                    MessageMenuPopup(menu)
                }
            }
        }
    }
}

/** The send-flight claim's key: the otid when the message has one, else its id. */
private fun UiMessage.sendFlightKey(): String {
    return clientMessageId?.takeIf { it.isNotBlank() } ?: id
}

/** A tap toggles a clamped prompt; a long press opens the message actions when there are any. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.promptBubbleClicks(state: PromptCardState, openMenu: (() -> Unit)?): Modifier {
    val actionsLabel = stringResource(Res.string.rows_message_actions)
    val haptics = LocalHaptics.current
    return combinedClickable(
        role = Role.Button,
        onClickLabel = null,
        onLongClickLabel = actionsLabel,
        onLongClick = openMenu?.let { open -> { haptics.play(LettaHapticCue.LongPress); open() } },
        onClick = { if (state.canToggle) state.expanded = !state.expanded },
    )
}

/** The bubble itself: its tint and shape, its body laid out in a padded row. */
@Composable
private fun PromptBubbleSurface(
    style: PromptBubbleStyle,
    modifier: Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = style.shape,
        color = style.container,
        contentColor = style.content,
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = ChatRowSpacing.bubblePaddingHorizontal,
                vertical = ChatRowSpacing.bubblePaddingVertical,
            ),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
            content = content,
        )
    }
}

@Composable
private fun RowScope.PromptBody(
    message: UiMessage,
    state: PromptCardState,
    style: PromptBubbleStyle,
    callbacks: ChatRowCallbacks,
) {
    Column(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(ChatRowSpacing.messagePart)) {
        // Another agent's message: who sent it to whom heads the bubble, in the bubble's own ink.
        val combined = message.mayCombineInputs()
        if (!combined) {
            PromptSender(message, callbacks, style)
            PromptRole(message, style)
        }
        if (message.attachments.isNotEmpty()) PromptImages(message, callbacks)
        if (message.content.isNotBlank()) PromptText(message.content, state)
        if (combined) {
            Text(stringResource(Res.string.rows_includes_agent), style = ChatRowType.roleLabel, color = style.label)
            PromptSender(message, callbacks, style)
        }
    }
}

@Composable
private fun PromptImages(message: UiMessage, callbacks: ChatRowCallbacks) {
    val attachments = remember(message.attachments) { message.attachments.toImmutableList() }
    // Docked at the top of the timeline, they are cut to a strip as the copy docks, so the
    // prompt never eats the reply's room; the row in the list keeps them full size.
    val docked = Modifier.dockedCompaction(
        LocalDockedPromptCompaction.current, ChatRowDimens.dockedPromptImageMaxHeight, attachmentShape(),
    )
    // One image is bounded and several are a carousel, as in every row. Only the docked copy of a
    // prompt with several images shrinks them to a compact strip (with a "+N" for any it cannot fit).
    val compact = LocalDockedPromptCompaction.current != null
    // Only the images compact as the copy docks; audio and video controls keep their size.
    ChatMediaAttachments(attachments, callbacks.onImageTap) { tap, cell ->
        if (compact && tap.images.size > 1) {
            ChatImageThumbnailStrip(tap = tap, modifier = docked.then(cell))
        } else {
            ChatImageAttachments(tap = tap, modifier = docked.then(cell))
        }
    }
}

@Composable
private fun PromptText(content: String, state: PromptCardState) {
    // Expanded height is capped with internal scrolling so the bubble never outgrows the
    // viewport. No SelectionContainer: it would swallow the bubble's toggle clicks, and the
    // copy action carries the full text.
    Box(
        modifier = if (state.expanded) {
            Modifier.heightIn(max = ChatRowDimens.promptExpandedMaxHeight).verticalScroll(rememberScrollState())
        } else {
            Modifier
        },
    ) {
        Text(
            text = content,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (state.expanded) Int.MAX_VALUE else ChatRowDimens.promptCollapsedMaxLines,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!state.expanded) state.overflowed = it.hasVisualOverflow },
        )
    }
}

@Composable
private fun PromptExpandToggle(state: PromptCardState) {
    if (!state.canToggle) return
    DisclosureButton(LineDisclosure(state.expanded, PromptDisclosureLabels) { state.expanded = !state.expanded })
}

/** A long prompt's "show all": "Expand prompt" / "Collapse prompt", spoken open / closed. */
private val PromptDisclosureLabels = LineDisclosureLabels(
    Res.string.rows_expand_prompt,
    Res.string.rows_collapse_prompt,
    DefaultDisclosureLabels.expandedState,
    DefaultDisclosureLabels.collapsedState,
)

// mergeQueuedTurnInput inserts a newline text part. Once flattened, it is indistinguishable
// from a paragraph break. Credit participation below the text, not authorship of the whole row.
internal fun UiMessage.mayCombineInputs(): Boolean =
    agentMessageProvenance?.transport == "letta-code" && ('\n' in content || "<task-notification>" in content)

@Composable
private fun PromptSender(message: UiMessage, callbacks: ChatRowCallbacks, style: PromptBubbleStyle) {
    if (message.agentMessageProvenance == null) return
    Box(Modifier.testTag(ChatRowTestTags.PROMPT_PROVENANCE)) {
        ProvenanceLabel(message, callbacks, contentColor = style.content)
    }
}

@Composable
private fun PromptRole(message: UiMessage, style: PromptBubbleStyle) {
    // A failed send always says so, even mid-group.
    if (style.showsRole || message.isSendFailed) {
        val role = stringResource(style.role)
        Text(
            text = if (message.isSendFailed) stringResource(Res.string.rows_role_not_sent, role) else role,
            style = ChatRowType.roleLabel,
            color = if (message.isSendFailed) MaterialTheme.colorScheme.error else style.label,
        )
    }
}
