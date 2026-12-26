package ca.oculair.baken.ui.context

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerBinding
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerController
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerEntry
import ca.oculair.baken.data.repository.modelcontrol.ProviderManagementController
import ca.oculair.baken.ui.components.isPointerHost
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.modelcontrol.ModelPickerActions
import ca.oculair.baken.ui.modelcontrol.LocalModelPickerEffortSection
import ca.oculair.baken.ui.modelcontrol.ModelPickerContent
import ca.oculair.baken.ui.modelcontrol.ModelPickerTags
import ca.oculair.baken.ui.modelcontrol.ModelsEditActions
import ca.oculair.baken.ui.modelcontrol.ModelsEditContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The one model picker of every platform, open while [binding] says so. "Search models", the
 * "Recent" group, the models under their providers (each one's effort options in a flyout or sheet
 * when the host picks efforts), "Refresh Models" and "Edit Models…", which gives way to the Models sheet ("Add
 * provider…" goes to the host's Providers page). [selectedValue] marks the current model. A pane is
 * a sheet on a phone and a dialog on a pointer window.
 */
@Composable
internal fun ModelPickerHost(binding: ModelPickerBinding, selectedValue: String?) {
    ModelPickerHost(binding, selectedValue, effort = null)
}

/**
 * [ModelPickerHost] with [effort], the selected model's effort choices, under the list: the
 * composer's one model control offers model and effort in the same pane. Picking an effort closes
 * the pane, as picking a model does.
 */
@Composable
internal fun ModelPickerHost(binding: ModelPickerBinding, selectedValue: String?, effort: ModelPickerEffortSection?) {
    // Outlives the Models sheet, so the chat's re-read after it closes is not cancelled with it.
    val scope = rememberCoroutineScope()
    val editor = binding.editor
    when {
        binding.pickerOpen -> ModelPickerPane(binding, selectedValue, effort)
        binding.editorOpen && editor != null -> ModelsEditorPane(binding, editor) { scope.launch { binding.onModelsEdited() } }
    }
}

@Composable
private fun ModelPickerPane(binding: ModelPickerBinding, selectedValue: String?, effort: ModelPickerEffortSection?) {
    val scope = rememberCoroutineScope()
    val controller = remember(binding) { ModelPickerController(scope, binding.source) }
    LaunchedEffect(controller, selectedValue) { controller.setSelected(selectedValue) }
    LaunchedEffect(controller) { controller.ensureLoaded() }
    val state by controller.state.collectAsState()
    val toolsets = remember(binding) { binding.toolsets?.invoke(scope) }
    val toolsetFlow = remember(toolsets) {
        toolsets?.state ?: kotlinx.coroutines.flow.MutableStateFlow(ca.oculair.baken.data.toolsets.ToolsetState())
    }
    val toolsetState by toolsetFlow.collectAsState()
    val actions = rememberPickerActions(binding, controller).copy(
        availableToolsets = toolsetState.available.map {
            ca.oculair.baken.data.transport.appserver.AppServerToolset(it.id, it.displayName)
        },
        currentToolset = toolsetState.preference,
        onSelectToolset = toolsets?.let { it::select },
        toolsetError = toolsetState.error,
    )
    val closingEffort = effort?.copy(
        onSelect = { choice ->
            binding.close()
            effort.onSelect(choice)
        },
    )
    LettaPane(LettaPaneKind.Modal, onDismiss = binding::close) {
        // Provided inside the pane: a host may draw its panes away from this call site.
        CompositionLocalProvider(LocalModelPickerEffortSection provides closingEffort) {
            ModelPickerContent(
                state = state,
                actions = actions,
                modifier = Modifier.testTag(ModelPickerTags.PANE),
                autoFocusSearch = isPointerHost(),
            )
        }
    }
}

/** One pick per opening: a second tap while the pane animates away is ignored; re-picking the current model changes nothing. */
@Composable
private fun rememberPickerActions(binding: ModelPickerBinding, controller: ModelPickerController): ModelPickerActions {
    var picked by remember { mutableStateOf(false) }
    fun once(pick: () -> Unit) {
        if (!picked) {
            picked = true
            pick()
        }
        binding.close()
    }
    return ModelPickerActions.bind(
        controller = controller,
        onSelect = { entry: ModelPickerEntry -> once { if (!entry.selected) binding.selectModel(entry) } },
        onEditModels = binding.editor?.let { binding::editModels },
        // An effort pick applies even on the current model: it changes the effort.
        onEffortSelected = binding.onEffortSelected?.let { { entry, effort -> once { binding.selectEffort(entry, effort) } } },
        rememberedEffort = binding::rememberedEffort,
    )
}

/** "Models": show or hide each model in the picker; "Add provider…" opens the host's Providers page. */
@Composable
private fun ModelsEditorPane(
    binding: ModelPickerBinding,
    editor: (CoroutineScope) -> ProviderManagementController,
    afterClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val controller = remember(binding) { editor(scope) }
    LaunchedEffect(controller) { if (controller.state.value.sections.isEmpty()) controller.refresh() }
    val state by controller.state.collectAsState()
    val close: () -> Unit = {
        binding.close()
        afterClose()
    }
    val actions = remember(controller, binding) {
        ModelsEditActions.bind(
            controller = controller,
            onClose = close,
            onAddProvider = binding.onAddProvider?.let { add ->
                {
                    binding.close()
                    add()
                }
            },
        )
    }
    LettaPane(LettaPaneKind.Modal, onDismiss = close) {
        ModelsEditContent(state = state, actions = actions, autoFocusSearch = isPointerHost())
    }
}
