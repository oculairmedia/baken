package ca.oculair.baken.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.settings.SettingsOption
import ca.oculair.baken.data.settings.SettingsAction
import ca.oculair.baken.data.settings.SettingsDrafts
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.ui.components.choice.LettaChoiceOption
import ca.oculair.baken.ui.components.choice.LettaRadioChoice
import ca.oculair.baken.ui.components.choice.LettaRadioList
import ca.oculair.baken.ui.components.choice.LettaSegment
import ca.oculair.baken.ui.components.choice.LettaSegmentedChoice
import ca.oculair.baken.ui.components.choice.LettaSegmentedControl
import ca.oculair.baken.ui.components.foundation.LettaCard
import ca.oculair.baken.ui.components.foundation.LettaControlRow
import ca.oculair.baken.ui.components.foundation.LettaQrCode
import ca.oculair.baken.ui.components.foundation.LettaQrModules
import ca.oculair.baken.ui.components.foundation.LettaRowLabel
import ca.oculair.baken.ui.components.foundation.LettaToggleRow
import ca.oculair.baken.ui.components.picker.LettaPicker
import ca.oculair.baken.ui.components.picker.LettaPickerSpec
import ca.oculair.baken.ui.components.picker.PickMode
import ca.oculair.baken.ui.components.picker.PickerCallbacks
import ca.oculair.baken.ui.components.picker.PickerItem
import ca.oculair.baken.ui.components.picker.PickerPane
import ca.oculair.baken.ui.components.picker.PickerSearch
import ca.oculair.baken.ui.components.picker.PickerSection
import ca.oculair.baken.ui.host.LettaConfirmPane
import ca.oculair.baken.ui.host.LettaConfirmRequest
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.host.LocalOverlayHost
import ca.oculair.baken.ui.host.PaneAnchor
import ca.oculair.baken.ui.host.showPasteBlockedHint
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.text.ClipboardPasteButton
import ca.oculair.baken.ui.text.writePlainText
import ca.oculair.baken.ui.components.foundation.LettaBusyBar
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import ca.oculair.baken.ui.theme.tokens.LettaFieldTokens
import ca.oculair.baken.ui.components.foundation.LettaNavChevron
import kotlinx.coroutines.launch

/** Uses the Providers page's quieter row and field presentation without changing settings behavior. */
internal val LocalProviderSettingsRows = staticCompositionLocalOf { false }

/** Test handles of the settings primitives; a row's tag is its prefix plus the row key. */
object SettingsSectionTags {
    const val SECTION_PREFIX = "settings-section-"
    const val ROW_PREFIX = "settings-row-"
    const val OPTION_PREFIX = "settings-option-"
    const val ACTION_PREFIX = "settings-action-"
    const val PROBLEM_PREFIX = "settings-problem-"
    const val PASTE_PREFIX = "settings-paste-"
}

/**
 * A settings card's heading: its key (the test tag), its title and an optional explanation.
 * [showTitle] false leaves the title to the group header above the card (a group's own section).
 */
internal data class SettingsHeader(val key: String, val title: String, val supporting: String? = null, val showTitle: Boolean = true)

/**
 * One settings card, drawn by the shared [LettaCard].
 * Every Settings row on every platform is drawn by the [SettingsScope] rows inside one of these, from
 * the row models in ca.oculair.baken.data.settings; a platform describes its own sections as data.
 */
@Composable
internal fun SettingsSection(header: SettingsHeader, modifier: Modifier = Modifier, content: @Composable SettingsScope.() -> Unit) {
    LettaCard(modifier = modifier.fillMaxWidth().testTag(SettingsSectionTags.SECTION_PREFIX + header.key)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.sm),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            if (header.showTitle) {
                Text(
                    header.title,
                    style = LettaTextStyles.titleSemibold,
                    modifier = Modifier.padding(top = LettaDimens.Space.sm),
                )
            }
            header.supporting?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SettingsScope.content()
        }
    }
}

/**
 * The rows a [SettingsSection] holds. Toggle, choice, info, status and link rows share one anatomy
 * (label, one-line helper, trailing value, a whole-row hit target); fields, buttons, notes, logs and
 * progress keep their own shape.
 */
internal object SettingsScope {
    /** A switch: the whole row toggles it. */
    @Composable
    fun ToggleRow(row: SettingsRow.Toggle) {
        val lock = LocalSettingsLock.current
        val enabled = row.enabled && lock == null
        val label = LettaRowLabel(row.title, lock ?: row.supporting, enabled, supportingMaxLines = Int.MAX_VALUE)
        val tag = Modifier.testTag(SettingsSectionTags.ROW_PREFIX + row.key)
        if (LocalProviderSettingsRows.current) {
            ProviderRowSurface {
                LettaControlRow(
                    label = label,
                    modifier = tag,
                    interaction = Modifier.toggleable(row.checked, enabled = enabled, role = Role.Switch, onValueChange = row.onChange),
                ) {
                    Switch(
                        checked = row.checked,
                        onCheckedChange = null,
                        enabled = enabled,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.secondary,
                            checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                            checkedBorderColor = MaterialTheme.colorScheme.secondary,
                        ),
                    )
                }
            }
        } else {
            LettaToggleRow(label = label, checked = row.checked, onCheckedChange = row.onChange, modifier = tag)
        }
    }

    /**
     * One of the row's options. A segmented control when the row is [SettingsRow.Choice.inline], or
     * on a pointer for three options or fewer; otherwise the current value, opening a bottom sheet on
     * touch and an anchored list on a pointer.
     */
    @Composable
    fun ChoiceRow(row: SettingsRow.Choice) {
        val lock = LocalSettingsLock.current
        if (LocalProviderSettingsRows.current) {
            ProviderRowSurface { ListChoice(row, lock) }
        } else {
            when {
                row.segmentedOn(LocalLettaHost.current.input) -> SegmentedChoice(row, lock)
                row.radioList() -> RadioChoice(row, lock)
                else -> ListChoice(row, lock)
            }
        }
    }

    /**
     * A text field with its label above it, showing [value]; edits go to [onValueChange]. A secret
     * row hides its text behind a show/hide toggle; [paste] adds a Paste button, which focuses the field
     * and says to paste with the keyboard when the clipboard cannot be read. The row's problem marks it
     * invalid once something is typed, in words under the field.
     */
    @Composable
    fun TextFieldRow(row: SettingsRow.Text, value: String, paste: Boolean = false, onValueChange: (String) -> Unit) {
        val enabled = LocalSettingsLock.current == null
        var revealed by rememberSaveable(row.key) { mutableStateOf(false) }
        val problem = row.problem?.invoke(value)?.takeIf { value.isNotBlank() }
        val focus = remember { FocusRequester() }
        val overlays = LocalOverlayHost.current
        val onPasteBlocked: () -> Unit = {
            focus.requestFocus()
            overlays?.showPasteBlockedHint()
        }
        val providerStyle = LocalProviderSettingsRows.current
        val scheme = MaterialTheme.colorScheme
        val field: @Composable () -> Unit = {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                label = if (providerStyle) ({ Text(row.title) }) else null,
                placeholder = row.placeholder?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                isError = problem != null,
                supportingText = fieldSupport(row, problem),
                singleLine = row.lines <= 1,
                minLines = row.lines.coerceAtLeast(1),
                visualTransformation = if (row.secret && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = if (row.numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
                trailingIcon = fieldTrailing(row, FieldExtras(paste, revealed, { revealed = !revealed }, onValueChange, onPasteBlocked)),
                colors = if (providerStyle) OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = scheme.surfaceContainer,
                    focusedContainerColor = scheme.surfaceContainer,
                    unfocusedBorderColor = scheme.outlineVariant.copy(alpha = LettaFieldTokens.REST_ALPHA),
                    focusedBorderColor = scheme.outline,
                    focusedLabelColor = scheme.onSurfaceVariant,
                    cursorColor = scheme.onSurface,
                ) else OutlinedTextFieldDefaults.colors(),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
            )
        }
        if (providerStyle) {
            field()
        } else {
            Column(Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs),
                verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
                Text(row.title, style = MaterialTheme.typography.labelLarge)
                field()
            }
        }
    }

    /** A row of buttons; the primary one is filled. */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun ActionRow(key: String, actions: List<ActionButton>) {
        val unlocked = LocalSettingsLock.current == null
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + key),
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            actions.forEach { action ->
                val tag = Modifier.testTag(SettingsSectionTags.ACTION_PREFIX + action.key)
                val enabled = action.enabled && unlocked
                if (action.primary) {
                    Button(onClick = action.onClick, enabled = enabled, modifier = tag) { Text(action.label) }
                } else {
                    OutlinedButton(onClick = action.onClick, enabled = enabled, modifier = tag) { Text(action.label) }
                }
            }
        }
    }

    /** A fact: its label at the start, its value at the end; a click copies the value. */
    @Composable
    fun InfoRow(row: SettingsRow.Info) {
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val copy = Modifier.clickable(onClickLabel = COPY_LABEL, role = Role.Button) {
            scope.launch { clipboard.writePlainText(row.value) }
        }
        if (LocalProviderSettingsRows.current) {
            ProviderRowSurface {
                Column(Modifier.fillMaxWidth().then(copy).testTag(SettingsSectionTags.ROW_PREFIX + row.key)) {
                    Text(row.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        row.value,
                        style = MaterialTheme.typography.bodySmall,
                        color = row.tone.color(MaterialTheme.colorScheme.onSurfaceVariant),
                    )
                    row.supporting?.let { ProviderHint(it) }
                }
            }
        } else {
            SettingsRowFrame(
                SettingsSectionTags.ROW_PREFIX + row.key,
                RowWords(row.title, row.supporting),
                enabled = true,
                interaction = copy,
            ) {
                Text(
                    row.value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = row.tone.color(MaterialTheme.colorScheme.onSurfaceVariant),
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
    }

    /** A state with its badge: a dot or glyph and words. */
    @Composable
    fun StatusRow(row: SettingsRow.Status) {
        if (LocalProviderSettingsRows.current) {
            ProviderRowSurface {
                Column(Modifier.testTag(SettingsSectionTags.ROW_PREFIX + row.key)) {
                    Text(row.title, style = MaterialTheme.typography.bodyLarge)
                    row.supporting?.let { ProviderHint(it) }
                    SettingsStatusBadge(row.status)
                }
            }
        } else {
            SettingsRowFrame(SettingsSectionTags.ROW_PREFIX + row.key, RowWords(row.title, row.supporting), enabled = true) {
                SettingsStatusBadge(row.status)
            }
        }
    }

    /** One action as a row; a destructive one reads red and asks first. */
    @Composable
    fun LinkRow(row: SettingsRow.Link) {
        val lock = LocalSettingsLock.current
        val enabled = row.enabled && lock == null
        var asking by remember { mutableStateOf(false) }
        val confirm = row.confirm
        SettingsRowFrame(
            tag = SettingsSectionTags.ROW_PREFIX + row.key,
            words = RowWords(row.title, lock ?: row.supporting, row.destructive),
            enabled = enabled,
            interaction = Modifier.clickable(enabled = enabled, role = Role.Button) {
                if (confirm != null) {
                    asking = true
                } else {
                    row.onClick()
                }
            },
        ) {
            row.value?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (!row.destructive) LettaNavChevron()
        }
        if (asking && confirm != null) {
            LettaConfirmPane(
                request = LettaConfirmRequest(title = confirm.title, message = confirm.message, confirmLabel = confirm.confirmLabel),
                onConfirm = {
                    asking = false
                    row.onClick()
                },
                onDismiss = { asking = false },
            )
        }
    }

    /** A line of explanation or status in its tone's colour, with its tone's glyph. */
    @Composable
    fun NoteRow(row: SettingsRow.Note) {
        val color = row.status.tone.color(MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            row.status.tone.glyph?.let {
                Icon(it, contentDescription = null, tint = color, modifier = Modifier.size(LettaDimens.Control.iconSm))
            }
            Text(row.status.text, style = MaterialTheme.typography.bodySmall, color = color)
        }
    }

    /** Monospaced text on a well, for a log tail. */
    @Composable
    fun CodeRow(row: SettingsRow.Code) {
        Text(
            text = row.text,
            style = LettaTextStyles.mono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)
                .padding(LettaDimens.Space.md)
                .testTag(SettingsSectionTags.ROW_PREFIX + row.key),
        )
    }

    /** A progress bar with an optional label under it; a null fraction is indeterminate. */
    @Composable
    fun ProgressRow(row: SettingsRow.Progress) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            val fraction = row.fraction
            if (fraction != null) {
                LettaBusyBar(progress = { fraction })
            } else {
                LettaBusyBar()
            }
            row.label?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** A code to scan from another device, centred, as wide as the row allows up to the QR width. */
@Composable
internal fun QrRow(row: SettingsRow.Qr) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
        contentAlignment = Alignment.Center,
    ) {
        LettaQrCode(
            LettaQrModules(row.size, row.isDark),
            Modifier.widthIn(max = LettaDimens.Pane.qrCodeMaxWidth).semantics { contentDescription = row.description },
        )
    }
}

@Composable
private fun ProviderHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ProviderRowSurface(content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.xs)) { content() }
    }
}

/** A button of a [SettingsScope.ActionRow]. */
internal data class ActionButton(val key: String, val label: String,
    val onClick: () -> Unit, val primary: Boolean = false, val enabled: Boolean = true)

/** [SettingsAction] as a button over the section's current drafts. */
internal fun SettingsAction.toButton(drafts: SettingsDrafts): ActionButton = ActionButton(
    key = key,
    label = label,
    onClick = { run(drafts) },
    primary = primary,
    enabled = enabled && enabledFor?.invoke(drafts) != false,
)

@Composable
private fun SegmentedChoice(row: SettingsRow.Choice, lock: String?) {
    val enabled = row.enabled && lock == null
    val current = row.options.firstOrNull { it.key == row.selected }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = LettaDimens.Control.minTouchTarget)
            .padding(vertical = LettaDimens.Space.xs)
            .testTag(SettingsSectionTags.ROW_PREFIX + row.key),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        RowWordsColumn(RowWords(row.title, lock ?: row.supporting ?: current?.description), enabled)
        LettaSegmentedControl(
            choice = LettaSegmentedChoice(
                segments = row.options.map { LettaSegment(it.key, it.label) },
                selected = row.selected,
                enabled = enabled,
                tagPrefix = SettingsSectionTags.OPTION_PREFIX + row.key + "-",
            ),
            onSelect = row.onSelect,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * A choice whose every option says what it means, and that is short enough to show whole: each option
 * on its own row with its description, so they can be compared, instead of a menu showing one.
 */
internal fun SettingsRow.Choice.radioList(): Boolean =
    !alwaysList && options.size <= RADIO_CHOICE_COUNT && options.all { !it.description.isNullOrBlank() }

@Composable
private fun RadioChoice(row: SettingsRow.Choice, lock: String?) {
    val enabled = row.enabled && lock == null
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = LettaDimens.Space.xs).testTag(SettingsSectionTags.ROW_PREFIX + row.key),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        RowWordsColumn(RowWords(row.title, lock ?: row.supporting), enabled)
        LettaRadioList(
            choice = LettaRadioChoice(
                options = row.options.map {
                    LettaChoiceOption(it.key, it.label, it.description, tag = SettingsSectionTags.OPTION_PREFIX + row.key + "-" + it.key)
                },
                selected = row.selected,
                enabled = enabled,
            ),
            onSelect = row.onSelect,
        )
    }
}

@Composable
private fun ListChoice(row: SettingsRow.Choice, lock: String?) {
    val enabled = row.enabled && lock == null
    var open by remember { mutableStateOf(false) }
    val current = row.options.firstOrNull { it.key == row.selected }
    val interaction = Modifier.clickable(enabled = enabled, role = Role.DropdownList) { open = true }
    val picker: @Composable () -> Unit = { ChoicePickerWhenOpen(row, open) { open = false } }
    if (LocalProviderSettingsRows.current) {
        ProviderListChoice(row, current, lock, interaction, picker)
    } else {
        StandardListChoice(row, current, lock, enabled, interaction, picker)
    }
}

/** The choice picker while it is open; picking a different option selects it, and any pick or dismissal closes it. */
@Composable
private fun ChoicePickerWhenOpen(row: SettingsRow.Choice, open: Boolean, close: () -> Unit) {
    if (!open) return
    ChoicePicker(row, onPick = { picked ->
        close()
        if (picked != row.selected) row.onSelect(picked)
    }, onDismiss = close)
}

/** The Providers page's style: title and detail on the left, a chevron on the right. */
@Composable
private fun ProviderListChoice(
    row: SettingsRow.Choice,
    current: SettingsOption?,
    lock: String?,
    interaction: Modifier,
    picker: @Composable () -> Unit,
) {
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().then(interaction)
                .testTag(SettingsSectionTags.ROW_PREFIX + row.key).padding(vertical = LettaDimens.Space.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            Column(Modifier.weight(1f)) {
                Text(row.title, style = MaterialTheme.typography.bodyLarge)
                val detail = providerChoiceDetail(current, lock ?: row.supporting ?: current?.description)
                if (detail.isNotEmpty()) ProviderHint(detail)
            }
            LettaNavChevron()
        }
        picker()
    }
}

/** The selected option's label and the row's explanation, each once, joined for the Providers page. */
private fun providerChoiceDetail(current: SettingsOption?, explanation: String?): String =
    listOfNotNull(current?.label?.takeIf { it.isNotBlank() }, explanation).distinct().joinToString(" - ")

/** The standard settings style: the selected label in the trailing slot. */
@Composable
private fun StandardListChoice(
    row: SettingsRow.Choice,
    current: SettingsOption?,
    lock: String?,
    enabled: Boolean,
    interaction: Modifier,
    picker: @Composable () -> Unit,
) {
    SettingsRowFrame(
        tag = SettingsSectionTags.ROW_PREFIX + row.key,
        words = RowWords(row.title, lock ?: row.supporting ?: current?.description),
        enabled = enabled,
        interaction = interaction,
    ) {
        Box {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
                Text(
                    current?.label.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LettaNavChevron()
            }
            picker()
        }
    }
}

/** A field's trailing controls and what they act on. */
private class FieldExtras(
    val paste: Boolean,
    val revealed: Boolean,
    val onToggleReveal: () -> Unit,
    val onValueChange: (String) -> Unit,
    val onPasteBlocked: () -> Unit,
)

private fun fieldSupport(row: SettingsRow.Text, problem: String?): (@Composable () -> Unit)? = when {
    problem != null -> {
        { Text(problem, modifier = Modifier.testTag(SettingsSectionTags.PROBLEM_PREFIX + row.key)) }
    }
    row.supporting != null -> {
        { Text(row.supporting.orEmpty()) }
    }
    else -> null
}

private fun fieldTrailing(row: SettingsRow.Text, extras: FieldExtras): (@Composable () -> Unit)? {
    if (!row.secret && !extras.paste) return null
    return {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (extras.paste) PasteButton(row.key, extras.onValueChange, extras.onPasteBlocked)
            if (row.secret) SecretToggle(extras.revealed, extras.onToggleReveal)
        }
    }
}

/** The field's Paste, tagged with the row's key; a refused read calls [onBlocked]. */
@Composable
private fun PasteButton(key: String, onPaste: (String) -> Unit, onBlocked: () -> Unit) {
    ClipboardPasteButton(onPaste = onPaste, onBlocked = onBlocked, modifier = Modifier.testTag(SettingsSectionTags.PASTE_PREFIX + key))
}

@Composable
private fun SecretToggle(revealed: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(
            imageVector = if (revealed) LettaIcons.VisibilityOff else LettaIcons.Visibility,
            contentDescription = if (revealed) "Hide" else "Show",
        )
    }
}

@Composable
private fun ChoicePicker(row: SettingsRow.Choice, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val items = row.options.map { option ->
        PickerItem(
            key = option.key,
            value = option.key,
            title = option.label,
            subtitle = option.description,
            testTag = SettingsSectionTags.OPTION_PREFIX + row.key + "-" + option.key,
        )
    }
    LettaPicker(
        spec = LettaPickerSpec(
            sections = listOf(PickerSection(key = row.key, title = null, items = items)),
            query = query,
            mode = PickMode.Single,
            selected = setOf(row.selected),
            search = if (row.options.size > SEARCHABLE_CHOICE_COUNT) PickerSearch() else null,
        ),
        callbacks = PickerCallbacks(onQuery = { query = it }, onPick = { onPick(it.value) }, onDismiss = onDismiss),
        // A bottom sheet on touch, a list anchored under the value on a pointer.
        pane = PickerPane(kind = LettaPaneKind.Adaptive(PaneAnchor.BelowEnd), title = row.title),
    )
}

/** A choice longer than this gets a search field. */
private const val SEARCHABLE_CHOICE_COUNT = 8

/** A pointer shows a choice of this many options or fewer as a segmented control. */
private const val SEGMENTED_CHOICE_COUNT = 3

/** The most options a choice shows whole as a radio list; more go in its menu. */
private const val RADIO_CHOICE_COUNT = 5

/** Whether this choice draws as a segmented control on [input]: always when inline, never when always a
 * list, else a short choice on a pointer. */
internal fun SettingsRow.Choice.segmentedOn(input: LettaInput): Boolean {
    if (inline) return true
    if (alwaysList) return false
    val short = options.size <= SEGMENTED_CHOICE_COUNT
    return short && input == LettaInput.Pointer
}

private const val COPY_LABEL = "Copy"
