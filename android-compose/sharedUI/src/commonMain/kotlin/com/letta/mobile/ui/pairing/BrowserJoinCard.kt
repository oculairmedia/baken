package com.letta.mobile.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.letta.mobile.data.pairing.QrModules
import com.letta.mobile.data.pairing.join.machine.BrowserJoinState
import com.letta.mobile.data.pairing.join.ComparisonCode
import com.letta.mobile.ui.components.foundation.LettaSpinner
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.tokens.LettaTextStyles

/** What the browser's sign-in card can do. */
class BrowserJoinActions(
    /** "The codes are different": tells the host no. */
    val onCodesDiffer: () -> Unit,
    /** Starts over with a fresh code after an expired or refused sign-in. */
    val onNewCode: () -> Unit,
)

/**
 * The browser's sign-in card: the QR another device scans, then the six digits to compare, then the result.
 * [link] is the QR's text (shown under it so a camera-less device can paste it); [qr] its drawn modules, null
 * when no QR could be drawn. A null [state] is the listener still binding. [problem] replaces everything with
 * why no code can be shown (no identity in a private window, the relay unreachable) and a way to try again.
 */
@Composable
fun BrowserJoinCard(
    state: BrowserJoinState?,
    link: String?,
    qr: QrModules?,
    actions: BrowserJoinActions,
    modifier: Modifier = Modifier,
    problem: String? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth().widthIn(max = LettaDimens.Pane.modalWidth).testTag(JoinTags.BROWSER_CARD),
        shape = MaterialTheme.shapes.large,
        tonalElevation = LettaDimens.Space.hair,
    ) {
        Column(
            modifier = Modifier.padding(LettaDimens.Space.lg).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            Text(JoinStrings.BROWSER_TITLE, style = LettaTextStyles.titleMediumSemibold)
            when {
                problem != null -> Result(problem, actions.onNewCode)
                state == null -> Preparing()
                state is BrowserJoinState.ShowingCode -> ShowingCode(link, qr)
                state is BrowserJoinState.Waiting -> Compare(state.code, actions.onCodesDiffer)
                state is BrowserJoinState.Admitted -> Result(JoinStrings.BROWSER_ADMITTED, onNewCode = null)
                state is BrowserJoinState.Expired -> Result(JoinStrings.BROWSER_EXPIRED, actions.onNewCode)
                state is BrowserJoinState.Refused -> Result(JoinStrings.refusal(state.reason), actions.onNewCode)
            }
        }
    }
}

@Composable
private fun Preparing() {
    LettaSpinner(size = LettaDimens.Control.spinnerLg)
    Note(JoinStrings.BROWSER_PREPARING)
}

@Composable
private fun ShowingCode(link: String?, qr: QrModules?) {
    Note(JoinStrings.BROWSER_STEPS)
    if (qr != null) {
        Surface(color = Color.White, shape = MaterialTheme.shapes.large, modifier = Modifier.testTag(JoinTags.BROWSER_QR)) {
            QrModulesImage(
                qr,
                modifier = Modifier
                    .padding(LettaDimens.Space.md)
                    .widthIn(min = LettaDimens.Pane.qrCodeMinWidth, max = LettaDimens.Pane.qrCodeMaxWidth)
                    .clearAndSetSemantics { contentDescription = JoinStrings.BROWSER_QR_DESCRIPTION },
            )
        }
    }
    if (link != null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
            Text(JoinStrings.LINK_LABEL, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(link, style = LettaTextStyles.mono, modifier = Modifier.testTag(JoinTags.BROWSER_LINK))
        }
    }
}

@Composable
private fun Compare(code: ComparisonCode, onCodesDiffer: () -> Unit) {
    Text(JoinStrings.BROWSER_COMPARE_TITLE, style = MaterialTheme.typography.titleSmall)
    ComparisonCodeText(code, Modifier.testTag(JoinTags.BROWSER_CODE))
    Note(JoinStrings.BROWSER_COMPARE_BODY)
    OutlinedButton(onClick = onCodesDiffer, modifier = Modifier.testTag(JoinTags.CODES_DIFFER)) { Text(JoinStrings.CODES_DIFFER) }
}

@Composable
private fun Result(text: String, onNewCode: (() -> Unit)?) {
    Text(text, textAlign = TextAlign.Center, modifier = Modifier.testTag(JoinTags.BROWSER_RESULT))
    if (onNewCode == null) {
        LettaSpinner(size = LettaDimens.Control.spinnerLg)
    } else {
        Button(onClick = onNewCode, modifier = Modifier.testTag(JoinTags.NEW_CODE)) { Text(JoinStrings.NEW_CODE) }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The six digits in two groups, read digit by digit by screen readers. */
@Composable
internal fun ComparisonCodeText(code: ComparisonCode, modifier: Modifier = Modifier) {
    Text(
        JoinStrings.spaced(code),
        style = LettaTextStyles.monoCode,
        modifier = modifier.clearAndSetSemantics { contentDescription = JoinStrings.spoken(code) },
    )
}
