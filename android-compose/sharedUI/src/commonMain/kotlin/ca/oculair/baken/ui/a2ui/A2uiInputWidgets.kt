package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.a2ui.A2uiBindingResolver
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun A2uiRenderContext.A2uiTextField(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val binding = component.raw["value"] ?: component.raw["text"]
    val explicitPath = binding.bindingPath()?.let(renderScope::resolvePath)
    // letta-mobile-lwmo: when the agent omits an explicit value path, route
    // input through a synthetic data-model slot keyed by component id so
    // $componentId.value references in user_action contexts can resolve
    // the typed value. Previously this case wrote to Compose-local state
    // only (letta-mobile-ykkl), making the value invisible to action
    // emission. The synthetic path stays under a reserved /_inputs/
    // namespace to avoid colliding with agent-declared paths.
    val effectivePath = explicitPath ?: component.syntheticInputPath()
    val literalDefault = component.resolveInputValue(surface, binding, renderScope)
    val observedAtPath by surface.dataModel.observe(effectivePath)
    val label = resolveBindingText(component.raw["label"], surface, renderScope)
    val placeholder = resolveBindingText(component.raw["placeholder"], surface, renderScope)
    val fieldType = component.raw.stringValue("textFieldType", "variant", "type").orEmpty()
    val validation = component.raw.stringValue("validationRegexp")

    val value = if (explicitPath != null) {
    // Bound surfaces: existing behavior - read from the observed binding.
        literalDefault
    } else {
        // Unbound surfaces: synthetic data-model slot drives display; literal
        // binding (if any) is the initial default until the user types.
        observedAtPath?.let(A2uiBindingResolver::displayText) ?: literalDefault
    }
    val validationError = component.validationError(
        value = value,
        surface = surface,
        renderScope = renderScope,
        legacyValidation = validation,
    )
    val isError = validationError != null

    OutlinedTextField(
        value = value,
        onValueChange = { next ->
            surface.dataModel.applyPatch(
                path = effectivePath,
                value = component.inputValue(next, fieldType),
            )
        },
        modifier = modifier
            .fillMaxWidth()
            .testTag(A2uiTestTags.TEXT_FIELD),
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it) } },
        isError = isError,
        readOnly = surfaceSubmitting,
        supportingText = when {
            surfaceSubmitting -> ({ Text("submitting...") })
            isError -> ({ Text(validationError) })
            else -> null
        },
        singleLine = fieldType != "longText",
        minLines = if (fieldType == "longText") 3 else 1,
        keyboardOptions = fieldKeyboard(fieldType),
        visualTransformation = if (fieldType == "obscured") {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
    )
}

@Composable
internal fun A2uiRenderContext.A2uiBooleanInput(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
    kind: A2uiBooleanInputKind,
) {
    val binding = component.raw["value"] ?: component.raw["checked"] ?: component.raw["selected"]
    val effectivePath = component.inputPath(binding, renderScope)
    val observedAtPath by surface.dataModel.observe(effectivePath)
    val defaultChecked = component.resolveInputValue(surface, binding, renderScope).toBooleanStrictOrNull() ?: false
    val checked = observedAtPath?.let(A2uiBindingResolver::displayText)?.toBooleanStrictOrNull() ?: defaultChecked
    val label = component.resolveControlLabel(surface, renderScope)
    val haptic = LocalHapticFeedback.current

    fun update(next: Boolean) {
        if (next != checked) {
            if (next) A2uiHaptics.toggleOn(haptic) else A2uiHaptics.toggleOff(haptic)
        }
        surface.dataModel.applyPatch(path = effectivePath, value = JsonPrimitive(next))
    }

    A2uiControlRow(A2uiRowAction(kind.role, !surfaceSubmitting) { update(!checked) }, label, modifier) {
        when (kind) {
            A2uiBooleanInputKind.Checkbox -> Checkbox(
                checked = checked,
                onCheckedChange = { update(it) },
                enabled = !surfaceSubmitting,
                modifier = Modifier.testTag(kind.testTag),
            )
            A2uiBooleanInputKind.Switch -> Switch(
                checked = checked,
                onCheckedChange = { update(it) },
                enabled = !surfaceSubmitting,
                modifier = Modifier.testTag(kind.testTag),
            )
        }
    }
}

private val A2uiBooleanInputKind.role: Role
    get() = when (this) {
        A2uiBooleanInputKind.Checkbox -> Role.Checkbox
        A2uiBooleanInputKind.Switch -> Role.Switch
    }

/** What tapping an [A2uiControlRow] does: the [role] it announces, whether it is [enabled], and the [onClick]. */
private class A2uiRowAction(val role: Role, val enabled: Boolean, val onClick: () -> Unit)

/**
 * One choice row of an input (a checkbox, switch or radio choice): the [control], then its [label],
 * the whole row the tap target. The label dims while the surface is submitting.
 */
@Composable
private fun A2uiControlRow(action: A2uiRowAction, label: String?, modifier: Modifier = Modifier, control: @Composable () -> Unit) {
    Row(
        modifier = modifier.fillMaxWidth().clickable(enabled = action.enabled, role = action.role, onClick = action.onClick),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        control()
        label?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = if (action.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun A2uiRenderContext.A2uiRadio(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val (effectivePath, value, label) = singleSelection(component)
    val options = component.resolveRadioOptions(surface, renderScope)
    val haptic = LocalHapticFeedback.current

    if (options.isEmpty()) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }

    fun update(next: String) {
        if (next != value) A2uiHaptics.segmentTick(haptic)
        surface.dataModel.applyPatch(path = effectivePath, value = JsonPrimitive(next))
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(A2uiTestTags.RADIO),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        label?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        options.forEach { option ->
            A2uiControlRow(A2uiRowAction(Role.RadioButton, !surfaceSubmitting) { update(option.key) }, option.label) {
                RadioButton(
                    selected = value == option.key,
                    onClick = { update(option.key) },
                    enabled = !surfaceSubmitting,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun A2uiRenderContext.A2uiChoicePicker(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val binding = component.raw["value"] ?: component.raw["selected"]
    val explicitPath = binding.bindingPath()?.let(renderScope::resolvePath)
    val effectivePath = explicitPath ?: component.syntheticInputPath()
    val literalDefault = resolveBindingElement(binding, surface, renderScope)
    val observedAtPath by surface.dataModel.observe(effectivePath)
    var localSelection by remember(component.id) { mutableStateOf(literalDefault.choiceSelection()) }
    val selected = choiceValue(observedAtPath.choiceSelection(), explicitPath, literalDefault.choiceSelection(), localSelection)
    val label = component.resolveControlLabel(surface, renderScope)
    val options = component.resolveRadioOptions(surface, renderScope)
    val multiSelect = component.allowsMultipleChoices()
    val useChips = component.usesChoiceChips(options.size)
    val haptic = LocalHapticFeedback.current

    if (options.isEmpty()) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }

    fun update(next: String) {
        val nextSelection = selected.withChoice(next, multiSelect)
        if (nextSelection != selected) A2uiHaptics.segmentTick(haptic)
        val nextValue = nextSelection.asChoiceValue(multiSelect)
        surface.dataModel.applyPatch(path = effectivePath, value = nextValue)
        if (explicitPath == null) {
            localSelection = nextSelection
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (surfaceSubmitting) Modifier.semantics { disabled() } else Modifier)
            .testTag(A2uiTestTags.CHOICE_PICKER),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        label?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (useChips) {
            ChoiceChips(options, selected, ::update)
        } else {
            ChoiceRows(options, selected, multiSelect, ::update)
        }
    }
}

private fun fieldKeyboard(type: String): KeyboardOptions = KeyboardOptions(
    keyboardType = when (type) {
        "number" -> KeyboardType.Number
        "obscured" -> KeyboardType.Password
        else -> KeyboardType.Text
    },
)

private fun A2uiComponent.allowsMultipleChoices(): Boolean =
    when (raw.stringValue("selectionMode", "selection").orEmpty().lowercase()) {
        "multi", "multiple" -> true
        else -> false
    }

private fun A2uiComponent.usesChoiceChips(count: Int): Boolean =
    when (raw.stringValue("displayMode", "mode").orEmpty().lowercase()) {
        "chips", "chip" -> true
        "checkbox", "radio", "list" -> false
        else -> count <= ChoicePickerSegmentedOptionLimit
    }

private fun Set<String>.withChoice(next: String, multiple: Boolean): Set<String> = when {
    !multiple -> linkedSetOf(next)
    next in this -> this - next
    else -> this + next
}

@Composable
private fun A2uiRenderContext.ChoiceChips(
    options: List<A2uiRadioOption>,
    selected: Set<String>,
    update: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        options.forEach { option ->
            FilterChip(
                selected = option.key in selected,
                onClick = { update(option.key) },
                enabled = !surfaceSubmitting,
                modifier = Modifier.testTag(A2uiTestTags.CHOICE_PICKER_CHIP_OPTION),
                label = {
                    Text(
                        text = option.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@Composable
private fun A2uiRenderContext.ChoiceRows(
    options: List<A2uiRadioOption>,
    selected: Set<String>,
    multiSelect: Boolean,
    update: (String) -> Unit,
) {
    options.forEach { option ->
        val role = if (multiSelect) Role.Checkbox else Role.RadioButton
        A2uiControlRow(
            A2uiRowAction(role, !surfaceSubmitting) { update(option.key) },
            option.label,
            Modifier.testTag(A2uiTestTags.CHOICE_PICKER_LIST_OPTION),
        ) {
            if (multiSelect) {
                Checkbox(
                    checked = option.key in selected,
                    onCheckedChange = { update(option.key) },
                    enabled = !surfaceSubmitting,
                )
            } else {
                RadioButton(
                    selected = option.key in selected,
                    onClick = { update(option.key) },
                    enabled = !surfaceSubmitting,
                )
            }
        }
    }
}

private fun choiceValue(
    observed: Set<String>,
    explicitPath: String?,
    literal: Set<String>,
    local: Set<String>,
): Set<String> = observed.ifEmpty { if (explicitPath != null) literal else local }

private fun Set<String>.asChoiceValue(multiple: Boolean) =
    if (multiple) JsonArray(map(::JsonPrimitive)) else JsonPrimitive(firstOrNull().orEmpty())

internal data class A2uiSingleSelection(val path: String, val value: String, val label: String?)

/** Radio and dropdown show the same binding and write their choices to the same path. */
@Composable
internal fun A2uiRenderContext.singleSelection(component: A2uiComponent): A2uiSingleSelection {
    val binding = component.raw["value"] ?: component.raw["selected"]
    val effectivePath = component.inputPath(binding, renderScope)
    val observedAtPath by surface.dataModel.observe(effectivePath)
    val defaultValue = component.resolveInputValue(surface, binding, renderScope)
    val value = observedAtPath?.let(A2uiBindingResolver::displayText) ?: defaultValue
    val label = component.resolveControlLabel(surface, renderScope)
    return A2uiSingleSelection(effectivePath, value, label)
}
