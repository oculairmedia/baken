package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.zIndex
import ca.oculair.baken.data.a2ui.A2uiBindingResolver
import ca.oculair.baken.data.a2ui.A2uiComponent
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun A2uiRenderContext.A2uiDateTimeInput(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val input = dateInput(component)
    val (value, label, effectivePath) = input
    val enableDate = component.raw.booleanValue("enableDate") ?: true
    val enableTime = component.raw.booleanValue("enableTime") ?: false
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var pendingDateMillis by remember { mutableStateOf(value.toDateMillis()) }
    val haptic = LocalHapticFeedback.current
    val datePickerState = rememberDatePickerState(initialSelectedDateMillis = value.toDateMillis())
    val initialTime = input.initialTime
    val timePickerState = rememberTimePickerState(
        initialHour = initialTime.hour,
        initialMinute = initialTime.minute,
        is24Hour = true,
    )

    val field = DateFieldText(value, label, component.dateTimePlaceholder(enableDate, enableTime))
    DateField(field, modifier) {
        A2uiHaptics.contextClick(haptic)
        if (enableDate) showDatePicker = true else showTimePicker = true
    }

    fun submit(time: LocalTime?) {
        surface.dataModel.applyPatch(
            path = effectivePath,
            value = JsonPrimitive(formatDateTime(pendingDateMillis, time, enableDate, enableTime)),
        )
        A2uiHaptics.confirm(haptic)
    }

    if (showDatePicker) {
        PickerDialog("Select date", { showDatePicker = false }, { DatePicker(state = datePickerState) }) {
            pendingDateMillis = datePickerState.selectedDateMillis ?: pendingDateMillis
            showDatePicker = false
            if (enableTime) {
                A2uiHaptics.contextClick(haptic)
                showTimePicker = true
            } else {
                submit(null)
            }
        }
    }
    if (showTimePicker) {
        PickerDialog("Select time", { showTimePicker = false }, { TimeInput(state = timePickerState) }) {
            showTimePicker = false
            submit(LocalTime(timePickerState.hour, timePickerState.minute))
        }
    }
}

@Composable
private fun PickerDialog(title: String, dismiss: () -> Unit, picker: @Composable () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = picker,
        confirmButton = { TextButton(onClick = confirm) { Text("OK") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

private data class DateFieldText(val value: String, val label: String, val placeholder: String)

@Composable
private fun DateField(field: DateFieldText, modifier: Modifier, launch: () -> Unit) {
    val (value, label, placeholder) = field
    Box(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            readOnly = true,
            singleLine = true,
            placeholder = { Text(placeholder) },
        )
        // letta-mobile-ykkl: lift overlay above the OutlinedTextField's
        // internal Surface so taps reliably hit the picker-launch
        // clickable, not the (readOnly) field's focus handler.
        Box(
            modifier = Modifier
                .matchParentSize()
                .zIndex(1f)
                .clickable(onClickLabel = label, role = Role.Button, onClick = launch)
                .testTag(A2uiTestTags.DATE_TIME_INPUT),
        )
    }
}

@Composable
private fun A2uiRenderContext.dateInput(component: A2uiComponent): BoundDateInput {
    val binding = component.raw["value"] ?: component.raw["text"]
    val effectivePath = component.inputPath(binding, renderScope)
    val observedAtPath by surface.dataModel.observe(effectivePath)
    val value = observedAtPath?.let(A2uiBindingResolver::displayText)
        ?: component.resolveInputValue(surface, binding, renderScope)
    val label = resolveBindingText(component.raw["label"], surface, renderScope) ?: "Date and time"
    return BoundDateInput(value, label, effectivePath)
}

private data class BoundDateInput(val value: String, val label: String, val path: String) {
    val initialTime: LocalTime get() = value.toLocalTime() ?: LocalTime(12, 0)
}
