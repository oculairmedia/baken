package ca.oculair.baken.ui.shell.pages.conversations

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.first_agent_body
import ca.oculair.baken.sharedui.resources.first_agent_create
import ca.oculair.baken.sharedui.resources.first_agent_title
import ca.oculair.baken.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FirstAgentOffer(onCreate: (() -> Unit)?, modifier: Modifier = Modifier, button: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(LettaDimens.Space.lg)) {
        Text(stringResource(Res.string.first_agent_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(Res.string.first_agent_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onCreate != null) {
            FilledTonalButton(onClick = onCreate, modifier = button) { Text(stringResource(Res.string.first_agent_create)) }
        }
    }
}
