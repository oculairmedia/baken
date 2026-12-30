package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import androidx.compose.ui.unit.offset
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarLeading
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.ui.chat.surface.LocalChatLaneBounds
import ca.oculair.baken.ui.chat.surface.LANE_CARD
import ca.oculair.baken.ui.chat.surface.LANE_ABOVE_CARD
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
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
    val inChat: Boolean = true,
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
/**
 * The one choice between the two bars. With room, a pointer host has the bar that floats, round on all four corners, with
 * the agent beside it. In a window as narrow as the compact shell, and on Touch at any width, it is the phone's bar in
 * every respect: attached to the bottom, the agent above it while it works, the canvas in the "+" sheet. Only what the
 * input device itself decides (the soft keyboard, Enter) stays with [touchStyle].
 */
@Composable
internal fun mobileBar(): Boolean = touchStyle() || currentPaneWindowClass() == PaneWindowClass.Compact

@Composable
internal fun barPlacement(mini: MinimisedBarLayout?, dock: Boolean) = when {
    mini != null -> BarPlacement.Minimised
    dock -> BarPlacement.Card
    mobileBar() -> BarPlacement.Flush
    else -> BarPlacement.Floating
}

@Composable
private fun barLeading(back: Boolean, canvas: Boolean) = when {
    back -> BarLeading.Back
    canvas && !mobileBar() -> BarLeading.Canvas
    else -> BarLeading.None
}

@Composable
internal fun ComposerInputs.barSurface(): BarSurface {
    val mini = LocalMinimisedBarLayout.current
    val dock = mode == ChatSurfaceMode.Docked
    val canvas = inChat && mode == ChatSurfaceMode.FullScreen && host.openCanvas != null
    val placement = barPlacement(mini, dock)
    val leading = barLeading(dock || mini != null, canvas)
    return BarSurface(
        placement, leading,
        permissionMode = inChat && !dock,
        workingDirectory = inChat && !dock && capabilities.workingDirectory,
        sendOnly = !inChat,
        canvas = canvas,
        placeholder = composer.placeholder,
        fieldHeight = mini?.fieldHeight,
    )
}

@Composable
internal fun ChatComposerPanel(inputs: ComposerInputs, modifier: Modifier = Modifier) {
    LocalRecompositionProbe.current?.invoke(PROBE_COMPOSER)
    val composer = inputs.composer
    val uiState = inputs.uiState
    val actions = inputs.actions
    val surface = inputs.barSurface()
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
        surface = surface,
        onIntent = inputs.onIntent,
        decisions = decisions,
    )
    val images = rememberComposerImages(composer, actions, modifier)
    val parts = remember { mutableStateMapOf<String, Rect>() }
    PublishLaneBounds(parts, enabled = !surface.backToChat)
    ComposerPanel(model, images.attach, images.modifier.measuredAs(parts, PART_COMPOSER), parts)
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
private fun barBounds(surface: BarSurface): Modifier {
    val travel = LocalBarTravel.current
    val wide = barPlacement(null, false) == BarPlacement.Floating
    return Modifier.layout { measurable, constraints ->
        val page = travel?.invoke() ?: if (surface.backToChat) 0f else 1f
        val dock = if (surface.resizeHandles) 0 else (LettaDimens.Space.md * (1f - page)).roundToPx()
        val bottom = dock + if (wide) (LettaDimens.Space.lg * page).roundToPx() else 0
        val bar = measurable.measure(constraints.offset(-2 * dock, -bottom))
        layout(bar.width + 2 * dock, bar.height + bottom) { bar.placeRelative(dock, 0) }
    }
}

@Composable
private fun ComposerPanel(model: ComposerModel, attachImage: () -> Unit, modifier: Modifier, parts: SnapshotStateMap<String, Rect>) {
    val surface = model.surface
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
        if (mobileBar() && !surface.sendOnly) {
            Box(Modifier.pageContribution(surface)) { TouchCompanionSlot(model) }
        }
        ComposerCompanionRow(model) {
            ChatBar(model, attachImage, barBounds(surface).measuredAs(parts, PART_CARD))
        }
    }
}

@Composable
private fun ComposerAboveCard(model: ComposerModel, parts: SnapshotStateMap<String, Rect>) {
    val actions = model.actions
    // Voice mode's failures and missing setup with Retry or Set up (its card extends from the prompt bar).
    if (model.surface.sendOnly) return
    ComposerVoiceSlot()
    // The dock stays one compact bar; the directory is chrome of the full page.
    if (model.surface.workingDirectory) {
        model.composer.workingDirectory?.let { ComposerWorkingDirectoryRow(it, model.host.pickWorkingDirectory) }
    }
    // The mode is chrome of the full page, not of the compact dock. Its line sits under the pointer
    // card, its row in the Touch bar's "+" sheet; only its note stays here.
    if (model.surface.permissionMode) {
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

@Composable
internal fun Modifier.pageContribution(surface: BarSurface): Modifier {
    val travel = LocalBarTravel.current
    return clipToBounds().layout { measurable, constraints ->
        val fraction = travel?.invoke() ?: if (surface.backToChat) 0f else 1f
        val item = measurable.measure(constraints)
        layout(item.width, (item.height * fraction).toInt()) {
            if (fraction > 0f) item.placeRelativeWithLayer(0, 0) {
                alpha = fraction
                scaleY = fraction
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
            }
        }
    }
}
