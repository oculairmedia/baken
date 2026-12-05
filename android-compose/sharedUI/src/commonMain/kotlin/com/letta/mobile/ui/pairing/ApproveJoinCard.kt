package com.letta.mobile.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.machine.PhoneApproveState
import com.letta.mobile.ui.components.choice.LettaChoiceOption
import com.letta.mobile.ui.components.choice.LettaRadioChoice
import com.letta.mobile.ui.components.choice.LettaRadioList
import com.letta.mobile.ui.components.foundation.LettaSpinner
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.tokens.LettaTextStyles

/** What the approving device's sign-in card can do. */
class ApproveJoinActions(
    val onApprove: (JoinAccess) -> Unit,
    val onCancel: () -> Unit,
    /** Closes a finished card (done or failed). */
    val onDismiss: () -> Unit,
)

/**
 * The approving device's card for a browser sign-in: contacting the browser, then the code to compare with
 * the access to grant, then the result. Approve is offered only once the host is pending, so the code is
 * on screen before anything can be approved.
 */
@Composable
fun ApproveJoinCard(state: PhoneApproveState, actions: ApproveJoinActions, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().testTag(JoinTags.APPROVE_CARD),
        shape = MaterialTheme.shapes.large,
        tonalElevation = LettaDimens.Space.hair,
    ) {
        Column(
            modifier = Modifier.padding(LettaDimens.Space.lg).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            when (state) {
                is PhoneApproveState.Scanned -> Busy(JoinStrings.APPROVE_CONTACTING, actions.onCancel)
                is PhoneApproveState.Confirming -> Confirm(state, actions)
                is PhoneApproveState.Admitting -> Busy(JoinStrings.APPROVING, onCancel = null)
                is PhoneApproveState.Done -> Finished(JoinStrings.APPROVED, actions.onDismiss, JoinStrings.DONE)
                is PhoneApproveState.Failed -> Finished(JoinStrings.failure(state.reason), actions.onDismiss, JoinStrings.TRY_AGAIN)
            }
        }
    }
}

@Composable
private fun Busy(text: String, onCancel: (() -> Unit)?) {
    LettaSpinner(size = LettaDimens.Control.spinnerLg)
    Text(text, textAlign = TextAlign.Center)
    onCancel?.let { TextButton(onClick = it, modifier = Modifier.testTag(JoinTags.APPROVE_CANCEL)) { Text(JoinStrings.CANCEL) } }
}

@Composable
private fun ColumnScope.Confirm(state: PhoneApproveState.Confirming, actions: ApproveJoinActions) {
    var access by rememberSaveable { mutableStateOf(JoinAccess.CHAT.wire) }
    Text(JoinStrings.approveTitle(state.request.displayName), style = LettaTextStyles.titleMediumSemibold, textAlign = TextAlign.Center)
    Text(JoinStrings.APPROVE_COMPARE, style = MaterialTheme.typography.bodyMedium)
    ComparisonCodeText(state.code, Modifier.testTag(JoinTags.APPROVE_CODE))
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
        Text(JoinStrings.APPROVE_ACCESS_LABEL, style = MaterialTheme.typography.labelLarge)
        LettaRadioList(
            LettaRadioChoice(
                options = listOf(
                    LettaChoiceOption(JoinAccess.CHAT.wire, JoinStrings.ACCESS_CHAT, JoinStrings.ACCESS_CHAT_DESCRIPTION, tag = JoinTags.ACCESS_CHAT),
                    LettaChoiceOption(
                        JoinAccess.DESKTOP.wire, JoinStrings.ACCESS_DESKTOP, JoinStrings.ACCESS_DESKTOP_DESCRIPTION, tag = JoinTags.ACCESS_DESKTOP,
                    ),
                ),
                selected = access,
            ),
            onSelect = { access = it },
        )
    }
    Text(
        JoinStrings.approveNote(state.request.displayName),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // Cancel first: the safe choice is never the filled button's accidental neighbour.
    Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm), modifier = Modifier.align(Alignment.End)) {
        TextButton(onClick = actions.onCancel, modifier = Modifier.testTag(JoinTags.APPROVE_CANCEL)) { Text(JoinStrings.CANCEL) }
        Button(
            onClick = { actions.onApprove(JoinAccess.of(access) ?: JoinAccess.CHAT) },
            modifier = Modifier.testTag(JoinTags.APPROVE),
        ) { Text(JoinStrings.APPROVE) }
    }
}

@Composable
private fun Finished(text: String, onDismiss: () -> Unit, action: String) {
    Text(text, textAlign = TextAlign.Center, modifier = Modifier.testTag(JoinTags.APPROVE_RESULT))
    OutlinedButton(onClick = onDismiss, modifier = Modifier.testTag(JoinTags.APPROVE_DONE)) { Text(action) }
}
