package ca.oculair.baken.ui.chat.surface

import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.chat.branch.ConversationHolderSource

/** The same authenticated route as the shell, scoped to its subtree. */
internal val LocalChatHolder = staticCompositionLocalOf<ConversationHolderSource?> { null }
