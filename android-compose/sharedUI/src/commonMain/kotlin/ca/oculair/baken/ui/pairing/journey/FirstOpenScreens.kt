package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.ui.components.foundation.LettaCard
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.components.foundation.LettaSpinner
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.pairing.JoinStrings
import ca.oculair.baken.ui.shell.tokens.ShellDimens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.shellBrandMark
import ca.oculair.baken.ui.theme.tokens.LettaControlTokens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles

/**
 * One first-open screen: the brand at the top, then the screen's own content in a readable column, centred in
 * whatever width the window gives it (a phone, a tablet, a desktop window or a browser tab).
 */
@Composable
internal fun FirstOpenPage(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag(FirstOpenTags.SCREEN),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.widthIn(max = LettaDimens.Pane.modalWidth).fillMaxWidth().padding(LettaDimens.Space.xl),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
        ) {
            BrandRow()
            content()
        }
    }
}

@Composable
private fun BrandRow() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        Image(shellBrandMark(), contentDescription = null, modifier = Modifier.size(LettaControlTokens.iconButton))
        Text(ca.oculair.baken.data.model.DisplayNames.PRODUCT, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The page title and the sentence under it. */
@Composable
internal fun Heading(title: String, body: String? = null, centered: Boolean = false) {
    val align = if (centered) TextAlign.Center else TextAlign.Start
    Text(title, style = LettaTextStyles.pageTitle, textAlign = align, modifier = Modifier.fillMaxWidth())
    body?.let {
        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align, modifier = Modifier.fillMaxWidth())
    }
}

/** One of Welcome's two big choices. */
@Composable
internal fun ChoiceCard(icon: ImageVector, title: String, detail: String, tag: String, onClick: () -> Unit) {
    LettaCard(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Row(
            Modifier.padding(LettaDimens.Space.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
        ) {
            LettaIcon(icon, contentDescription = null, style = LettaIconStyle(size = LettaControlTokens.iconButton))
            Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
                Text(title, style = LettaTextStyles.titleSemibold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The six digits both screens show, read digit by digit by screen readers. */
@Composable
internal fun SixDigits(code: ComparisonCode, tag: String) {
    Text(
        JoinStrings.spaced(code),
        style = LettaTextStyles.monoCode,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics {
            liveRegion = LiveRegionMode.Polite
            this.contentDescription = JoinStrings.spoken(code)
        },
    )
}

/** The main action, full width. */
@Composable
internal fun PrimaryAction(text: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag(tag)) { Text(text) }
}

/** The quieter second way, full width. */
@Composable
internal fun SecondaryAction(text: String, tag: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(tag)) { Text(text) }
}

/** A text action under the others. */
@Composable
internal fun QuietAction(text: String, tag: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(tag)) { Text(text) }
}

/** The searching mark: a spinner the size of the prototype's pulse. */
@Composable
internal fun SearchingMark(label: String) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        LettaSpinner(size = ShellDimens.heroMark)
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = LettaDimens.Space.md).testTag(FirstOpenTags.LISTENING),
        )
    }
}

/** A big centred mark over a result: a check when it worked, an alert when it stopped. */
@Composable
internal fun ResultMark(ok: Boolean) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        LettaIcon(
            if (ok) LettaIcons.CheckCircle else LettaIcons.Error,
            contentDescription = null,
            style = LettaIconStyle(
                size = ShellDimens.heroMark,
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            ),
        )
    }
}

/** A card with a title over a value (the name this device goes by). */
@Composable
internal fun NamedCard(title: String, value: String, tag: String) {
    LettaCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(LettaDimens.Space.lg), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
            Text(title, style = LettaTextStyles.titleSemibold)
            Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag(tag))
        }
    }
}

/** A labelled text field (the server address). */
@Composable
internal fun LabelledField(label: String, value: String, tag: String, hint: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = hint?.let { { Text(it) } },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

/** Remembers a field's text across recomposition and rotation. */
@Composable
internal fun rememberField(initial: String = ""): FieldState {
    var text by rememberSaveable { mutableStateOf(initial) }
    return FieldState(text) { text = it }
}

/** A field's text and its setter. */
internal class FieldState(val text: String, val set: (String) -> Unit)
