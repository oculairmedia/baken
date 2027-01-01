package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chat_lookup_failed
import ca.oculair.baken.sharedui.resources.chat_lookup_list
import ca.oculair.baken.sharedui.resources.chat_lookup_missing
import ca.oculair.baken.sharedui.resources.chat_lookup_retry
import ca.oculair.baken.ui.chat.render.ConversationState
import org.jetbrains.compose.resources.stringResource

internal val LocalBackToChats = staticCompositionLocalOf<(() -> Unit)?> { null }

internal fun missingChat(state: ConversationState): Boolean? = (state as? ConversationState.Error)?.let {
    it.message.contains("Conversation ") && it.message.endsWith(" not found")
}

@Composable
internal fun ChatOpenError(state: ConversationState, retry: () -> Unit, modifier: Modifier) {
    val missing = missingChat(state) == true
    val back = LocalBackToChats.current
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(if (missing) Res.string.chat_lookup_missing else Res.string.chat_lookup_failed))
        if (missing && back != null) {
            TextButton(onClick = back) { Text(stringResource(Res.string.chat_lookup_list)) }
        } else {
            TextButton(onClick = retry) { Text(stringResource(Res.string.chat_lookup_retry)) }
        }
    }
}
