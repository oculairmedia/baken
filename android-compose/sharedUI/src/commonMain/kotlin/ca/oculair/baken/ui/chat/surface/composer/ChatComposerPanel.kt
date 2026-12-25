package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.ui.chat.surface.LocalChatLaneBounds
import ca.oculair.baken.ui.chat.surface.LANE_CARD
import ca.oculair.baken.ui.chat.surface.LANE_ABOVE_CARD
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.Box
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.chat.QueuedSendActions
import ca.oculair.baken.ui.chat.QueuedSendsPanel
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.liftAboveKeyboard
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.a11y.AccessibilityTraversal
import ca.oculair.baken.ui.a11y.accessibilityTraversal
import ca.oculair.baken.ui.host.PaneWindowClass
import ca.oculair.baken.ui.host.currentPaneWindowClass
import ca.oculair.baken.ui.theme.LettaDimens

/**
 * What the composer is drawn from: the session's draft, state and actions, the host's bindings,
 * the mode it is drawn for and where it raises mode transitions.
 */
@Immutable
internal data class ComposerInputs(
    val composer: ChatComposerUiState,
    val actions: ChatActions,
    val uiState: ChatUiState = ChatUiState(),
    val capabilities: ChatSurfaceCapabilities = ChatSurfaceCapabilities.Default,
    val host: ChatSurfaceHost = ChatSurfaceHost(),
    val platform: ChatSurfacePlatform = ChatSurfacePlatform.Default,
    val mode: ChatSurfaceMode = ChatSurfaceMode.FullScreen,
    val inChat: Boolean = false,
    val stop: ChatStop? = null,
    val onIntent: (ChatSurfaceIntent) -> Unit = {},
)

/**
 * The shared composer: queued sends, the prompt card, autocomplete,
 * attachments, model/context/working-directory chrome, send and stop.
 *
 * In [ChatSurfaceMode.Docked] it is the canvas's chat bar (one line, same draft, same send,
 * with an expand control raising [ChatSurfaceIntent.Expand]); in [ChatSurfaceMode.FullScreen]
 * (and the floating panel) it is the page's composer, where swipe-up on the prompt card raises
 * [ChatSurfaceIntent.OpenCanvas].
 */
@Composable
internal fun ChatComposerPanel(inputs: ComposerInputs, modifier: Modifier = Modifier) {
    LocalRecompositionProbe.current?.invoke(PROBE_COMPOSER)
    val composer = inputs.composer
    val uiState = inputs.uiState
    val actions = inputs.actions
    val mode = inputs.mode
    val decisions = remember(composer, uiState.isStreaming, uiState.isCancellingRun, inputs.stop) {
        ComposerDecisions.of(composer, uiState, inputs.stop)
    }
    val model = ComposerModel(
        composer = composer,
        uiState = uiState,
        actions = actions,
        capabilities = inputs.capabilities,
        host = inputs.host,
        platform = inputs.platform,
        mode = mode,
        onIntent = inputs.onIntent,
        decisions = decisions,
        dynamicBar = inputs.inChat && mode != ChatSurfaceMode.Docked,
    )
    val images = rememberComposerImages(composer, actions, modifier)
    val parts = remember { mutableStateMapOf<String, Rect>() }
    PublishLaneBounds(parts, enabled = mode != ChatSurfaceMode.Docked)
    if (model.dynamicBar || touchStyle()) {
        TouchComposerPanel(model, images.attach, images.modifier.measuredAs(parts, PART_COMPOSER), parts)
        return
    }
    Column(
        modifier = images.modifier
            .measuredAs(parts, PART_COMPOSER)
            .fillMaxWidth()
            .accessibilityTraversal(AccessibilityTraversal.COMPOSER)
            .liftAboveKeyboard()
            // Docked, the bar sits in the panel's corner: the same inset on the sides and the bottom.
            .padding(
                start = LettaDimens.Space.lg,
                end = LettaDimens.Space.lg,
                top = LettaDimens.Space.sm,
                bottom = if (mode == ChatSurfaceMode.Docked) LettaDimens.Space.lg else LettaDimens.Space.sm,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        ComposerAboveCard(model, parts)
        // The compact dock carries only the error; the context warning is chrome of the full page.
        val statuses = composerStatuses(model, withContextWarning = mode != ChatSurfaceMode.Docked)
        if (mode == ChatSurfaceMode.Docked) {
            VoiceCardDock(model.uiState) { DockedComposerBar(model, images.attach, statuses) }
        } else {
            Box(Modifier.measuredAs(parts, PART_CARD)) {
                ComposerCompanionRow(model) { VoiceCardDock(model.uiState) { ComposerPromptCard(model, images.attach, statuses) } }
            }
            ComposerUnderCardLine(model)
        }
    }
}

private data class ComposerImages(val attach: () -> Unit, val modifier: Modifier)

@Composable
private fun rememberComposerImages(
    composer: ChatComposerUiState,
    actions: ChatActions,
    modifier: Modifier,
): ComposerImages {
    val attacher = LocalComposerImageAttacher.current ?: rememberComposerImageAttacher()
    val ingress = platformComposerImageIngress
    return ComposerImages(
        attach = rememberComposerImagePicker(
            ComposerImagePickerTarget(
                maxAttachments = composer.maxAttachments,
                pendingCount = composer.attachments.size,
                limits = composer.attachmentLimits,
                onPicked = actions::attachImage,
                onError = actions::reportComposerError,
            ),
            attacher,
        ),
        modifier = if (ingress == null) modifier else modifier.then(ingress(attacher)),
    )
}

/**
 * The Touch composer: what stacks above the prompt (inset from the screen
 * edges), the companion above the bar while the agent works (full page only), then the flush bar
 * across the whole width. On the canvas the bar leads with a chevron back up to the chat.
 */
@Composable
private fun chatBarBounds(model: ComposerModel): Modifier {
    if (!model.dynamicBar) return Modifier
    return Modifier.widthIn(max = ChatColumnMaxWidth)
        .then(if (touchStyle()) Modifier else Modifier.testTag(ComposerTestTags.CARD))
}

/**
 * Whether the chat bar floats clear of the window's bottom edge: a pointer host with a wide window. On a phone and in a
 * narrow window it runs flush to the bottom, so only its top corners round.
 */
@Composable
private fun chatBarFloats(model: ComposerModel): Boolean =
    model.dynamicBar && !touchStyle() && currentPaneWindowClass() == PaneWindowClass.Wide

@Composable
private fun TouchComposerPanel(model: ComposerModel, attachImage: () -> Unit, modifier: Modifier, parts: SnapshotStateMap<String, Rect>) {
    val floating = chatBarFloats(model)
    Column(
        modifier = modifier.fillMaxWidth().accessibilityTraversal(AccessibilityTraversal.COMPOSER).liftAboveKeyboard(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().gapBelowWhenNotEmpty().padding(horizontal = LettaDimens.Space.md),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            ComposerAboveCard(model, parts)
        }
        if (model.mode != ChatSurfaceMode.Docked) TouchCompanionSlot(model)
        TouchComposerBar(
            model = model,
            onAttachImage = attachImage,
            floating = floating,
            modifier = Modifier.padding(bottom = if (floating) LettaDimens.Space.lg else 0.dp)
                .then(chatBarBounds(model)).measuredAs(parts, PART_CARD),
            leading = if (model.mode == ChatSurfaceMode.Docked) {
                { TouchOpenChatButton(onOpen = { model.onIntent(ChatSurfaceIntent.Expand) }) }
            } else {
                null
            },
        )
    }
}

/**
 * The line directly under the full page's card: the permission mode, then the keyboard hint and the
 * context indicator where the platform shows the hint. Nothing when it would hold neither.
 */
@Composable
private fun ComposerUnderCardLine(model: ComposerModel) {
    val permission = model.composer.permissionMode
    val hints = model.platform.showKeyboardHints
    if (permission == null && !hints) return
    // The mode takes its own width first (ellipsized if the line is narrower); the hint gives way.
    val leading: (@Composable RowScope.() -> Unit)? = if (permission == null) {
        null
    } else {
        { ComposerPermissionModeLine(permission, model.actions::setPermissionMode) }
    }
    ComposerHintRow(
        visible = hints && composerHintVisible(model.composer),
        contextUsage = model.composer.contextUsage.takeIf { model.contextInHintFooter },
        showHint = hints,
        leading = leading,
    )
}

/**
 * What stacks above the prompt: voice mode's notices, the working directory, suggestions, the queue.
 * The composer's own error is not here: it is attached to the prompt ([composerStatuses]).
 */
@Composable
private fun ComposerAboveCard(model: ComposerModel, parts: SnapshotStateMap<String, Rect>) {
    val actions = model.actions
    // Voice mode's failures and missing setup with Retry or Set up (its card extends from the prompt bar).
    ComposerVoiceSlot()
    // The dock stays one compact bar; the directory is chrome of the full page.
    if (model.showWorkingDirectory && model.mode != ChatSurfaceMode.Docked) {
        model.composer.workingDirectory?.let { ComposerWorkingDirectoryRow(it, model.host.pickWorkingDirectory) }
    }
    // The mode is chrome of the full page, not of the compact dock. Its line sits under the pointer
    // card, its row in the Touch bar's "+" sheet; only its note stays here.
    if (model.mode != ChatSurfaceMode.Docked) {
        model.composer.permissionMode?.let { state -> ComposerPermissionModeNoteRow(state) }
        ComposerAgentMentionChips(model.composer.text, actions::updateComposerText)
    }
    ComposerSuggestions(model.composer, model.decisions.autocomplete, actions)
    // Keep the queue and task disclosure in the standard above-card stack.
    ComposerQueue(model)
    ComposerRunningTasks(model, Modifier.measuredAs(parts, PART_SHELF)) { parts.remove(PART_SHELF) }
}

@Composable
private fun ComposerQueue(model: ComposerModel) {
    val actions = model.actions
    val editMove = rememberMoveEditor()
    QueuedSendsPanel(
        queue = model.uiState.sendQueue,
        actions = remember(actions, model.composer.text, editMove) {
            QueuedSendActions(
                onCancel = actions::cancelQueuedSend,
                onSendNow = actions::sendQueuedNow,
                onResume = { actions.resumeSendQueue() },
                // Edit: out of the queue, its words into the draft (after what is typed), its images back on it.
                onEdit = edit@{ item ->
                    if (editMove(item.kind, item.id.value)) return@edit
                    val draft = model.composer.text
                    actions.cancelQueuedSend(item.id)
                    actions.updateComposerText(if (draft.isBlank()) item.text else "$draft\n${item.text}")
                    item.attachments.forEach(actions::attachImage)
                },
            )
        },
        modifier = Modifier.widthIn(max = ChatColumnMaxWidth),
    )
}

private const val PART_COMPOSER = "composer"
private const val PART_CARD = "card"
private const val PART_SHELF = "shelf"

/** Records this element's root bounds in [parts] under [key]. */
private fun Modifier.measuredAs(parts: SnapshotStateMap<String, Rect>, key: String): Modifier =
    onGloballyPositioned { parts[key] = it.boundsInRoot() }

/**
 * Tells the chat lane around this composer where its prompt is and what stands above it
 * ([LANE_CARD], [LANE_ABOVE_CARD]), so the lane's scroll-to-latest button rests just above the
 * prompt unless something there is in its way. Nothing while [enabled] is false (the canvas dock).
 */
@Composable
private fun PublishLaneBounds(parts: SnapshotStateMap<String, Rect>, enabled: Boolean) {
    val lane = LocalChatLaneBounds.current ?: return
    // The band's own padding and gap: a band no taller than that holds nothing.
    val slackPx = with(LocalDensity.current) { (LettaDimens.Space.sm * 2 + LettaDimens.Space.hair).toPx() }
    LaunchedEffect(lane, parts, enabled, slackPx) {
        snapshotFlow { if (enabled) parts[PART_CARD] to aboveCardObstacle(parts, slackPx) else null to null }
            .collect { (card, above) ->
                if (card == null) lane.remove(LANE_CARD) else lane[LANE_CARD] = card
                if (above == null) lane.remove(LANE_ABOVE_CARD) else lane[LANE_ABOVE_CARD] = above
            }
    }
    DisposableEffect(lane) {
        onDispose {
            lane.remove(LANE_CARD)
            lane.remove(LANE_ABOVE_CARD)
        }
    }
}

/**
 * What above the prompt could sit under the scroll-to-latest button: nothing when the band between
 * the composer's top and the prompt holds only its padding; the chips' own extent when the shelf is
 * all it holds; else the whole band (the queue, a notice, suggestions span the column).
 */
private fun aboveCardObstacle(parts: Map<String, Rect>, slackPx: Float): Rect? {
    val composer = parts[PART_COMPOSER] ?: return null
    val card = parts[PART_CARD] ?: return null
    val band = Rect(composer.left, composer.top, composer.right, card.top)
    if (band.height <= slackPx) return null
    val shelf = parts[PART_SHELF]
    return if (shelf != null && band.height - shelf.height <= slackPx) shelf else band
}

/** One [LettaDimens.Space.sm] gap under the stack above the touch bar, only when that stack shows something. */
private fun Modifier.gapBelowWhenNotEmpty(): Modifier = layout { measurable, constraints ->
    val content = measurable.measure(constraints)
    val gap = if (content.height > 0) LettaDimens.Space.sm.roundToPx() else 0
    layout(content.width, constraints.constrainHeight(content.height + gap)) { content.placeRelative(0, 0) }
}
