package ca.oculair.baken.ui.canvas

import ca.oculair.baken.ui.scroll.rememberListFling
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.canvas.CanvasCheckpoint
import ca.oculair.baken.data.canvas.CanvasDeletedElement
import ca.oculair.baken.ui.components.foundation.LettaPanel
import ca.oculair.baken.ui.host.LettaAlertPane
import ca.oculair.baken.ui.host.LettaAlertSpec
import ca.oculair.baken.ui.host.LettaPaneButton
import ca.oculair.baken.ui.host.LettaPaneButtons
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.theme.LettaDimens

internal data class CanvasHistoryDialogState(
    val show: Boolean,
    val checkpoints: List<CanvasCheckpoint>,
    val deletedElements: List<CanvasDeletedElement> = emptyList(),
)

@Composable
internal fun CanvasHistoryDialog(
    state: CanvasHistoryDialogState,
    onDismiss: () -> Unit,
    onRestore: (CanvasCheckpoint) -> Unit,
    onRestoreElement: (CanvasDeletedElement) -> Unit = {},
) {
    if (!state.show) return
    val spec = LettaAlertSpec(
        "Revision History",
        LettaPaneButtons(confirm = LettaPaneButton("Close",
        onDismiss)),
        kind = LettaPaneKind.Modal
    )
    LettaAlertPane(spec, onDismiss) {
        CanvasHistoryContent(state.checkpoints, onRestore, state.deletedElements, onRestoreElement)
    }
}

@Composable
private fun CanvasHistoryContent(
    checkpoints: List<CanvasCheckpoint>,
    onRestore: (CanvasCheckpoint) -> Unit,
    deletedElements: List<CanvasDeletedElement>,
    onRestoreElement: (CanvasDeletedElement) -> Unit,
) {
    if (checkpoints.isEmpty() && deletedElements.isEmpty()) {
        Text("No revision checkpoints recorded yet.", style = MaterialTheme.typography.bodyMedium)
    } else {
        LazyColumn(
            flingBehavior = rememberListFling(),
            modifier = Modifier.fillMaxWidth().height(HISTORY_LIST_HEIGHT),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            if (deletedElements.isNotEmpty()) {
                item(key = "deleted-heading", contentType = "deleted-heading") {
                    Text("Deleted drawing items", style = MaterialTheme.typography.titleSmall)
                }
                items(
                    items = deletedElements,
                    key = { "deleted-${it.elementId}" },
                    contentType = { "deleted-element" },
                ) { element ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Deleted: ${element.elementId}", modifier = Modifier.weight(1f))
                        Button(onClick = { onRestoreElement(element) }) { Text("Restore") }
                    }
                }
            }
            items(
                items = checkpoints,
                key = { "checkpoint-${it.revision}" },
                contentType = { "checkpoint" },
            ) { cp -> CanvasHistoryCard(cp = cp, onRestore = { onRestore(cp) }) }
        }
    }
}

@Composable
private fun CanvasHistoryCard(
    cp: CanvasCheckpoint,
    onRestore: () -> Unit,
) {
    LettaPanel(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(LettaDimens.Space.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Revision ${cp.revision}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                val desc = if (cp.description.isNotBlank()) cp.description else "Actor: ${cp.actorId}"
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = onRestore,
                contentPadding = PaddingValues(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.xs),
            ) {
                Text("Restore", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
