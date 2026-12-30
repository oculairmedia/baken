package ca.oculair.baken.ui.canvas

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.union
import ca.oculair.baken.ui.canvas.viewer.LocalViewerBack
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerContext
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerId
import ca.oculair.baken.ui.canvas.plugin.CanvasViewerLeaveChecks
import ca.oculair.baken.ui.canvas.plugin.LocalCanvasViewerLeaveChecks
import ca.oculair.baken.ui.canvas.plugin.LocalCanvasDocumentCanvasContent
import ca.oculair.baken.ui.canvas.plugin.LocalCanvasDocumentViewers
import ca.oculair.baken.ui.components.foundation.LettaChipTab
import ca.oculair.baken.ui.components.foundation.LettaChipTabRow

/**
 * Selects a rendering of [session] while keeping that exact session mounted by its owner. Viewer
 * composition receives immutable document context, never a session mutation interface.
 */
@Composable
internal fun CanvasDocumentViewerHost(
    session: CanvasSession,
    modifier: Modifier = Modifier,
    chromeTopInset: Dp = 0.dp,
    beforeViewerChange: suspend () -> Boolean = { true },
    canvasContent: @Composable (Modifier) -> Unit,
) {
    var selectedViewerId by remember(session.canvasId) {
        mutableStateOf(CanvasDocumentViewerId.CANVAS)
    }
    val scope = rememberCoroutineScope()
    val leaveChecks = remember(session) { CanvasViewerLeaveChecks() }
    var switching by remember(session) { mutableStateOf(false) }
    val document by session.document.collectAsState()
    val viewers = LocalCanvasDocumentViewers.current
    LaunchedEffect(viewers, selectedViewerId) {
        if (!viewers.contains(selectedViewerId)) selectedViewerId = CanvasDocumentViewerId.CANVAS
    }
    val selectedViewer = viewers.viewerFor(selectedViewerId)
    val context = CanvasDocumentViewerContext(
        canvasId = session.canvasId,
        revision = document?.revision,
        sceneJson = document?.sceneJson,
    )

    val select: (CanvasDocumentViewerId) -> Unit = { id ->
        if (!switching && id != selectedViewer.id) {
            switching = true
            scope.launch {
                try {
                    if (beforeViewerChange() && leaveChecks.allowLeave()) selectedViewerId = id
                } finally {
                    switching = false
                }
            }
        }
    }
    CompositionLocalProvider(
        LocalCanvasDocumentCanvasContent provides { _, canvasModifier -> canvasContent(canvasModifier) },
        LocalCanvasViewerLeaveChecks provides leaveChecks,
    ) {
        ViewerFrame(selectedViewer.id, select, chromeTopInset, modifier) {
            key(selectedViewer) {
                selectedViewer.render(context, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun ViewerFrame(
    id: CanvasDocumentViewerId,
    select: (CanvasDocumentViewerId) -> Unit,
    chromeTopInset: Dp,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = LocalLettaHost.current.input == LettaInput.Touch && CanvasLayout.AUTO.resolve(maxWidth) == CanvasLayout.COMPACT
        val stacked = compact && id != CanvasDocumentViewerId.CANVAS
        val frame = if (stacked) Modifier.clearOfChrome(chromeTopInset) else Modifier
        // Keep the viewer and its effects mounted when a resize moves the tabs.
        Column(Modifier.fillMaxSize().then(frame), horizontalAlignment = Alignment.CenterHorizontally) {
            if (stacked) CanvasDocumentViewerToggle(id, select, compact = true)
            val toCanvas = { select(CanvasDocumentViewerId.CANVAS) }
            CompositionLocalProvider(LocalViewerBack provides toCanvas.takeIf { stacked }) { content() }
        }
        if (!stacked) {
            CanvasDocumentViewerToggle(
                id, select,
                Modifier.align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(top = chromeTopInset + VIEWER_TOGGLE_TOP_OFFSET),
                compact,
            )
        }
    }
}

/** Space already consumed as an inset by a host but not removed from the board viewport. */
internal val LocalCanvasViewerLift = compositionLocalOf<Modifier> { Modifier }

/** Keeps a view out from under the system bars, the app header, the bottom chrome and the keyboard. */
@Composable
private fun Modifier.clearOfChrome(top: Dp): Modifier {
    val keyboard = LocalCanvasImeInsets.current ?: WindowInsets.ime
    val chrome = WindowInsets(bottom = LocalCanvasChromeBottomInset.current)
    return then(LocalCanvasViewerLift.current)
        .windowInsetsPadding(WindowInsets.safeDrawing.union(keyboard).union(chrome))
        .padding(top = top)
}

@Composable
private fun CanvasDocumentViewerToggle(
    selectedId: CanvasDocumentViewerId,
    onSelect: (CanvasDocumentViewerId) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val target = if (compact) LettaControlTokens.minTouchTarget else Dp.Unspecified
    LettaChipTabRow(modifier = modifier.testTag(CANVAS_VIEWER_TOGGLE_TAG)) {
        LocalCanvasDocumentViewers.current.all.forEach { viewer ->
            LettaChipTab(
                text = viewer.label(),
                active = selectedId == viewer.id,
                onClick = { onSelect(viewer.id) },
                modifier = Modifier.sizeIn(minWidth = target, minHeight = target).testTag(canvasViewerOptionTag(viewer.id)),
            )
        }
    }
}

internal fun canvasViewerOptionTag(viewerId: CanvasDocumentViewerId): String = "canvas-viewer-${viewerId.value}"
internal const val CANVAS_VIEWER_TOGGLE_TAG = "canvas-viewer-toggle"
