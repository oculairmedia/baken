package com.letta.mobile.ui.document.workspace

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.letta.mobile.data.canvas.workspace.local.CanvasNotebookWorkspace
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.document_workspace_local_note
import com.letta.mobile.sharedui.resources.document_workspace_local_scope
import com.letta.mobile.ui.host.LettaPane
import com.letta.mobile.ui.host.LettaPaneKind
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Current local document entry for an existing canvas header slot. The modal keeps the canvas
 * mounted and blocks underlying navigation. Back, Escape, scrim and Close all await the shared
 * controller's durability barrier; failed closes retain the live draft and visible diagnostics.
 */
@Composable
fun LocalCanvasDocumentEntry(workspace: CanvasNotebookWorkspace, modifier: Modifier = Modifier) {
    val controller = workspace.controller
    var visible by remember(workspace) { mutableStateOf(controller.state.value.current != null) }
    val scope = rememberCoroutineScope()
    TextButton(
        onClick = {
            visible = true
            scope.launch { workspace.open() }
        },
        modifier = modifier.testTag("canvas-local-note"),
    ) {
        Text(stringResource(Res.string.document_workspace_local_note))
    }
    if (visible) {
        // A dialog stays mounted when dismissal is refused. A sheet can hide before its callback.
        LettaPane(
            kind = LettaPaneKind.Dialog,
            onDismiss = { scope.launch { if (controller.close()) visible = false } },
            testTag = "canvas-local-note-modal",
        ) {
            Text(stringResource(Res.string.document_workspace_local_scope))
            DocumentWorkspaceContent(controller, Modifier.fillMaxSize(), onClosed = { visible = false })
        }
    }
}
