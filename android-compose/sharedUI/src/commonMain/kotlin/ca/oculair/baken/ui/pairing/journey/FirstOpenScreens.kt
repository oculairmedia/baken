package ca.oculair.baken.ui.pairing.journey

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.BoxWithConstraints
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
import ca.oculair.baken.ui.scroll.verticalScroll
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
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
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
    // The page scaffold owns the edge-to-edge insets (system bars, cutouts, the keyboard on Advanced).
    LettaPageScaffold(modifier = modifier.testTag(FirstOpenTags.SCREEN)) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val listHeight = (maxHeight - LettaDimens.Pane.setupAroundList).coerceAtLeast(LettaDimens.Pane.setupListMin)
            CompositionLocalProvider(LocalListHeight provides listHeight) {
                Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
                    Column(
                        Modifier.widthIn(max = LettaDimens.Pane.modalWidth).fillMaxWidth().padding(LettaDimens.Space.xl),
                        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
                    ) {
                        BrandRow()
                        content()
                    }
                }
            }
        }
    }
}

/** How tall a list on a setup page may grow, so that what follows it stays on the screen. */
internal val LocalListHeight = compositionLocalOf { LettaDimens.Pane.setupListMin }

@Composable
private fun BrandRow() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        Image(shellBrandMark(), contentDescription = null, modifier = Modifier.size(LettaControlTokens.iconButton))
        Text(ca.oculair.baken.data.model.DisplayNames.PRODUCT, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A screen's words: its title and, under it, the sentence that says what to do. */
internal class Copy(val title: String, val body: String? = null)

/** One thing the person can do: what it says, its test tag, and what it does. */
internal class Action(val text: String, val tag: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** The page title and the sentence under it, centred over a result. */
@Composable
internal fun Heading(copy: Copy, centered: Boolean = false) {
    val align = if (centered) TextAlign.Center else TextAlign.Start
    Text(copy.title, style = LettaTextStyles.pageTitle, textAlign = align, modifier = Modifier.fillMaxWidth())
    copy.body?.let {
        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align, modifier = Modifier.fillMaxWidth())
    }
}

/** One of Welcome's two big choices: its [icon], its [copy] (the choice and who it is for) and its [action]. */
@Composable
internal fun ChoiceCard(icon: ImageVector, copy: Copy, action: Action) {
    LettaCard(onClick = action.onClick, modifier = Modifier.fillMaxWidth().testTag(action.tag)) {
        Row(
            Modifier.padding(LettaDimens.Space.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
        ) {
            LettaIcon(icon, contentDescription = null, style = LettaIconStyle(size = LettaControlTokens.iconButton))
            Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
                Text(copy.title, style = LettaTextStyles.titleSemibold)
                copy.body?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** The six digits both screens show, read digit by digit by screen readers. */
@Composable
internal fun SixDigits(code: ComparisonCode, modifier: Modifier) {
    Text(
        JoinStrings.spaced(code),
        style = LettaTextStyles.monoCode,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().semantics {
            liveRegion = LiveRegionMode.Polite
            this.contentDescription = JoinStrings.spoken(code)
        },
    )
}

/** The main action, full width. */
@Composable
internal fun PrimaryAction(action: Action) {
    Button(onClick = action.onClick, enabled = action.enabled, modifier = Modifier.fillMaxWidth().testTag(action.tag)) {
        Text(action.text)
    }
}

/** The quieter second way, full width. */
@Composable
internal fun SecondaryAction(action: Action) {
    FilledTonalButton(onClick = action.onClick, enabled = action.enabled, modifier = Modifier.fillMaxWidth().testTag(action.tag)) {
        Text(action.text)
    }
}

/** A text action under the others. */
@Composable
internal fun QuietAction(action: Action) {
    TextButton(onClick = action.onClick, modifier = Modifier.fillMaxWidth().testTag(action.tag)) { Text(action.text) }
}

/** The searching mark: a spinner the size of the prototype's pulse, over what is happening. */
@Composable
internal fun SearchingMark(copy: Copy) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        LettaSpinner(size = ShellDimens.heroMark)
        Text(
            copy.title,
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

/** A card with a title over a value (the name this device goes by); [valueModifier] tags the value. */
@Composable
internal fun NamedCard(copy: Copy, valueModifier: Modifier) {
    LettaCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(LettaDimens.Space.lg), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
            Text(copy.title, style = LettaTextStyles.titleSemibold)
            copy.body?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = valueModifier) }
        }
    }
}

/** A text field: [copy] is its label and placeholder, [field] its text; [modifier] tags it. */
@Composable
internal fun LabelledField(copy: Copy, field: FieldState, modifier: Modifier) {
    OutlinedTextField(
        value = field.text,
        onValueChange = field.set,
        label = { Text(copy.title) },
        placeholder = copy.body?.let { { Text(it) } },
        singleLine = true,
        modifier = modifier.fillMaxWidth(),
    )
}

/** Remembers a field's text across recomposition and rotation. */
@Composable
internal fun rememberField(): FieldState {
    var text by rememberSaveable { mutableStateOf("") }
    return FieldState(text) { text = it }
}

/** A field's text and its setter. */
internal class FieldState(val text: String, val set: (String) -> Unit)
