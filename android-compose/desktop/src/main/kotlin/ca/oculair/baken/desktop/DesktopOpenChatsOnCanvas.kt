package ca.oculair.baken.desktop

import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.chat.display.OpenChatsOnCanvas
import ca.oculair.baken.desktop.data.DesktopPreferences
import kotlinx.coroutines.Dispatchers

/** The process-wide "Open conversations on the canvas" preference; tests and previews provide their own. */
internal val LocalDesktopOpenChatsOnCanvas = staticCompositionLocalOf {
    OpenChatsOnCanvas(DesktopPreferences.store, Dispatchers.IO)
}
