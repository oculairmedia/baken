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
import ca.oculair.baken.sharedui.resources.chat_lookup_list
import ca.oculair.baken.sharedui.resources.chat_lookup_missing
import ca.oculair.baken.ui.chat.render.ConversationState
import org.jetbrains.compose.resources.stringResource

internal val LocalBackToChats = staticCompositionLocalOf<(() -> Unit)?> { null }

internal fun missingChat(state: ConversationState): Boolean = (state as? ConversationState.Error)?.notFound == true

@Composable
internal fun ChatOpenError(modifier: Modifier) {
    val back = LocalBackToChats.current
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(Res.string.chat_lookup_missing))
        if (back != null) TextButton(onClick = back) { Text(stringResource(Res.string.chat_lookup_list)) }
    }
}
