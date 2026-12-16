package com.letta.mobile.ui.canvas.library

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letta.mobile.data.canvas.library.CanvasLibraryController
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.ui.components.picker.LettaPicker
import com.letta.mobile.ui.components.picker.LettaPickerSpec
import com.letta.mobile.ui.components.picker.PickerCallbacks
import com.letta.mobile.ui.components.picker.PickerEmpty
import com.letta.mobile.ui.components.picker.PickerItem
import com.letta.mobile.ui.components.picker.PickerLoad
import com.letta.mobile.ui.components.picker.PickerPane
import com.letta.mobile.ui.components.picker.PickerSection
import com.letta.mobile.ui.components.picker.PickerSlots

/**
 * Searchable, accessible canvases from the shared library, reauthorized on each selection.
 * [currentSelection] is the semantic canvas ID; choosing a row only invokes [onSelect]. The host
 * must supply its save-before-switch action there. [onSetAgentDefault] is a separate, optional
 * authority: no default control appears without it, and selection never invokes it. [onNewCanvas]
 * is an explicit host action rather than a side effect of an empty library or missing target.
 */
@Composable
fun CanvasDocumentPicker(
    controller: CanvasLibraryController,
    currentSelection: CanvasId?,
    onSelect: (CanvasId) -> Unit,
    onNewCanvas: (() -> Unit)?,
    onDismiss: () -> Unit,
    onSetAgentDefault: ((CanvasId) -> Unit)? = null,
) {
    val state by controller.state.collectAsState()
    var query by remember(controller) { mutableStateOf("") }
    LaunchedEffect(controller) { controller.refresh() }
    // Hide cached metadata during revalidation or after a failure. Only fresh authorized results
    // reach the picker/search; the controller may retain snapshots for other library consumers.
    val ready = state.hasLoaded && !state.isLoading && state.error == null
    val choices = if (ready) state.documents.map { PickerItem(it.id.value, it.id, it.title) } else emptyList()
    val selected = currentSelection?.takeIf { id -> choices.any { it.value == id } }
    val load = when {
        state.isLoading || (!state.hasLoaded && state.error == null) -> PickerLoad.Loading
        state.error != null -> PickerLoad.Failed(checkNotNull(state.error))
        else -> PickerLoad.Ready
    }
    LettaPicker(
        spec = LettaPickerSpec(
            sections = listOf(PickerSection("canvases", null, choices)),
            query = query,
            selected = selected?.let { setOf(it.value) }.orEmpty(),
            load = load,
            empty = when {
                load == PickerLoad.Loading -> PickerEmpty("Loading canvases…")
                load is PickerLoad.Failed -> PickerEmpty("Canvases unavailable")
                choices.isEmpty() -> PickerEmpty("No accessible canvases")
                else -> null
            },
        ),
        callbacks = PickerCallbacks(
            onQuery = { query = it },
            onPick = { controller.select(it.value, onSelect) },
            onDismiss = onDismiss,
        ),
        pane = PickerPane(title = "Choose canvas"),
        slots = PickerSlots(footer = {
            if (state.error != null && !state.isLoading) {
                TextButton(onClick = controller::refresh) { Text("Retry") }
            }
            if (onSetAgentDefault != null && selected != null) {
                TextButton(onClick = { controller.select(selected, onSetAgentDefault) }) {
                    Text("Set as agent default")
                }
            }
            onNewCanvas?.let { create -> TextButton(onClick = create) { Text("New canvas") } }
        }),
    )
}
