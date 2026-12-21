package ca.oculair.baken.ui.chat.placement

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone

/** The focused chat's confirmed host and picker entry point are independent: placement may still be unknown. */
@Immutable
internal data class ChatExecution(val host: String?, val tone: LettaStatusTone?, val open: (() -> Unit)?)

internal val LocalChatExecution = compositionLocalOf<ChatExecution?> { null }
