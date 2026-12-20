package ca.oculair.baken.ui.chat.holder

import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.node.reattach.ConversationHolderSource

/** The same authenticated route as the shell, scoped to its subtree. */
internal val LocalChatHolder = staticCompositionLocalOf<ConversationHolderSource?> { null }
