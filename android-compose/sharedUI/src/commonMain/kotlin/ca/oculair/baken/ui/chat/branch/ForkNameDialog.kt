package ca.oculair.baken.ui.chat.branch

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.fork_dialog_body
import ca.oculair.baken.sharedui.resources.fork_dialog_cancel
import ca.oculair.baken.sharedui.resources.fork_dialog_confirm
import ca.oculair.baken.sharedui.resources.fork_dialog_name
import ca.oculair.baken.sharedui.resources.fork_dialog_title
import ca.oculair.baken.ui.host.purpose.PanePurpose
import ca.oculair.baken.ui.host.LettaAlertPane
import ca.oculair.baken.ui.host.LettaAlertSpec
import ca.oculair.baken.ui.host.LettaPaneButton
import ca.oculair.baken.ui.host.LettaPaneButtons
import org.jetbrains.compose.resources.stringResource

/** Test tags for [ForkNameDialog]. */
internal object ForkNameDialogTags {
    const val DIALOG = "fork_name_dialog"
    const val NAME = "fork_name_field"
    const val CONFIRM = "fork_name_confirm"
}

/**
 *  (G37): names a fork as it is made. The name is optional: left blank, the fork
 * keeps the title the backend gives it. Shared by the chat rows ("Fork from here") and the
 * conversation list's "Fork…".
 */
@Composable
internal fun ForkNameDialog(
    onFork: (name: String?) -> Unit,
    onDismiss: () -> Unit,
    initialName: String = "",
) {
    var name by remember { mutableStateOf(initialName) }
    val buttons = LettaPaneButtons(
        confirm = LettaPaneButton(
            stringResource(Res.string.fork_dialog_confirm),
            onClick = { onFork(name.trim().takeIf { it.isNotEmpty() }) },
            testTag = ForkNameDialogTags.CONFIRM,
        ),
        dismiss = LettaPaneButton(stringResource(Res.string.fork_dialog_cancel), onDismiss),
    )
    val spec = LettaAlertSpec(
        stringResource(Res.string.fork_dialog_title),
        buttons,
        testTag = ForkNameDialogTags.DIALOG,
        purpose = PanePurpose.Form,
    )
    LettaAlertPane(spec, onDismiss) {
        Text(stringResource(Res.string.fork_dialog_body), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(Res.string.fork_dialog_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(ForkNameDialogTags.NAME),
        )
    }
}
