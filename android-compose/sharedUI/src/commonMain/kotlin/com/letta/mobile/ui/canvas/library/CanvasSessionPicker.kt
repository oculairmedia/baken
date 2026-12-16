package com.letta.mobile.ui.canvas.library

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.library.CanvasLibraryController
import com.letta.mobile.data.canvas.library.CanvasMountController
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.ui.host.LettaPane
import com.letta.mobile.ui.host.LettaPaneKind

/**
 * Production board selector. The host's [onSelectCanvas] must persist the conversation binding.
 * After acknowledgement and reauthorization, [onSelectedSession] replaces the mounted session.
 * Missing reader/library or binding authority is explicitly unavailable, including on local boards.
 * [prepareCurrent] is the existing editor flush barrier, not a replacement editor lifecycle.
 */
@Composable
fun CanvasSessionPicker(
    session: CanvasSession,
    library: CanvasLibraryController? = null,
    prepareCurrent: suspend () -> Boolean = { false },
    onSelectCanvas: (suspend (CanvasId) -> Unit)? = null,
    onSelectedSession: ((CanvasSession) -> Unit)? = null,
) {
    CanvasSessionChoices(session, library, onSelect = if (onSelectCanvas != null && onSelectedSession != null) {
        { id, dismiss ->
            library?.switchTo(id, session, prepareCurrent, onSelectCanvas) { target ->
                onSelectedSession(target)
                dismiss()
            }
        }
    } else null)
}

/**
 * Authority-backed conversation picker. Selection runs the existing note/drawing close barriers
 * and changes only the conversation binding. The separate default action acknowledges only the
 * host default write; it never calls [onSelectedSession] or runs a close barrier.
 */
@Composable
fun CanvasSessionPicker(
    session: CanvasSession,
    mount: CanvasMountController,
    prepareCurrent: suspend () -> Boolean,
    onSelectedSession: (CanvasSession) -> Unit,
) {
    CanvasSessionChoices(
        session,
        mount.library,
        onSelect = { id, dismiss ->
            mount.switchTo(id, session, prepareCurrent) { target ->
                onSelectedSession(target)
                dismiss()
            }
        },
        onSetDefault = if (mount.agentId != null) {
            { id, dismiss -> mount.setAgentDefault(id, dismiss) }
        } else null,
    )
}

@Composable
private fun CanvasSessionChoices(
    session: CanvasSession,
    library: CanvasLibraryController?,
    onSelect: ((CanvasId, () -> Unit) -> Unit)?,
    onSetDefault: ((CanvasId, () -> Unit) -> Unit)? = null,
) {
    var showing by remember(library) { mutableStateOf(false) }
    TextButton(onClick = { showing = true }) { Text("Choose canvas") }
    if (!showing) return
    if (library == null || onSelect == null) {
        LettaPane(kind = LettaPaneKind.Modal, title = "Choose canvas", onDismiss = { showing = false }) {
            Text("Canvas selection is unavailable. Your current canvas stays open.")
        }
    } else {
        CanvasDocumentPicker(
            controller = library,
            currentSelection = session.canvasId,
            onSelect = { id -> onSelect(id) { showing = false } },
            onNewCanvas = null,
            onDismiss = { showing = false },
            onSetAgentDefault = onSetDefault?.let { save -> { id -> save(id) { showing = false } } },
        )
    }
}
