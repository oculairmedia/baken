package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import ca.oculair.baken.data.composer.ComposerEffort
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerBinding
import ca.oculair.baken.data.repository.modelcontrol.ModelPickerSource
import ca.oculair.baken.data.repository.modelcontrol.ReasoningEffortChoice
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_effort_default
import ca.oculair.baken.sharedui.resources.composer_effort_group
import ca.oculair.baken.sharedui.resources.composer_effort_header
import ca.oculair.baken.sharedui.resources.composer_effort_unavailable
import ca.oculair.baken.sharedui.resources.composer_model_fallback
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatModelHandle
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.context.ModelPickerEffortChoice
import ca.oculair.baken.ui.context.ModelPickerEffortSection
import ca.oculair.baken.ui.context.ModelPickerHost
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource

/** The current model's efforts, None … Max (the full upstream set, in order). */
private fun currentModelEfforts(model: ChatModelUiState): List<String> =
    ComposerEffort.sorted(model.options.firstOrNull { it.handle == model.currentHandle }?.reasoningEfforts.orEmpty())

/**
 * The picker's effort section for the current model: "Default" then its levels in ladder order, the
 * one in force selected, a choice written through [ChatActions.selectModel] as the conversation's
 * effort; for a model without levels, the reason instead. Null without a current model.
 */
@Composable
internal fun composerEffortSection(model: ChatModelUiState?, actions: ChatActions): ModelPickerEffortSection? {
    val handle = model?.currentHandle ?: return null
    val modelLabel = model.currentLabel.ifBlank { stringResource(Res.string.composer_model_fallback) }
    val efforts = currentModelEfforts(model)
    val choices = if (efforts.isEmpty()) emptyList() else effortChoices(efforts, model.currentEffort)
    return ModelPickerEffortSection(
        header = stringResource(Res.string.composer_effort_header),
        groupLabel = stringResource(Res.string.composer_effort_group, modelLabel),
        choices = choices,
        unavailableReason = if (efforts.isEmpty()) stringResource(Res.string.composer_effort_unavailable, modelLabel) else null,
        onSelect = { choice -> actions.selectModel(ChatModelHandle(handle), choice) },
    )
}

/** "Default" (the provider's), then each of [efforts], [current] selected (none selects "Default"). */
@Composable
private fun effortChoices(efforts: List<String>, current: String?): List<ModelPickerEffortChoice> {
    val default = ModelPickerEffortChoice(
        key = ModelPickerEffortChoice.DEFAULT_KEY,
        label = stringResource(Res.string.composer_effort_default),
        selected = current == null,
        choice = ReasoningEffortChoice.ProviderDefault,
    )
    return listOf(default) + efforts.map { effort ->
        ModelPickerEffortChoice(effort, ComposerEffort.labelOf(effort), effort == current, ReasoningEffortChoice.Named(effort))
    }
}

/**
 * The open picker over a plain [models] list (the agent editor's Model row), re-read through
 * [reload]: [onPick] gets the picked model's value; it shows no effort chips and no Models sheet.
 */
@Composable
internal fun rememberModelListPicker(
    models: StateFlow<List<LlmModel>>,
    reload: suspend () -> Unit,
    onPick: (String) -> Unit,
): ModelPickerBinding {
    val latestPick by rememberUpdatedState(onPick)
    val latestReload by rememberUpdatedState(reload)
    return remember(models) {
        ModelPickerBinding(
            source = ModelPickerSource.of(models) { latestReload() },
            onModelSelected = { entry -> latestPick(entry.value) },
            onEffortSelected = null,
            editor = null,
            onAddProvider = null,
            onModelsEdited = {},
        ).also(ModelPickerBinding::open)
    }
}

/** The one model picker over [binding], shown until a pick or a dismiss closes it, then [onDismiss]. */
@Composable
internal fun ModelListPicker(binding: ModelPickerBinding, selectedValue: String?, onDismiss: () -> Unit) {
    val latestDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(binding) {
        snapshotFlow { binding.pickerOpen }.first { open -> !open }
        latestDismiss()
    }
    ModelPickerHost(binding, selectedValue)
}
