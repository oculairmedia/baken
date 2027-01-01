@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package ca.oculair.baken.ui.window.desktop

import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import ca.oculair.baken.ui.text.nativeContextMenusActive

/** Packaged, opt-in mouse probe. Use the window's actual menu with a synthetic Paste action only. */
@Composable
internal fun DesktopMenuSmoke() {
    val state = remember { ContextMenuState() }
    val window = LocalWindowInfo.current
    val probe = remember(window) { MenuSmokeActions { window.isWindowFocused } }
    val native = nativeContextMenusActive()
    val open = state.status is ContextMenuState.Status.Open
    LocalTextContextMenu.current.Area(probe, state) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "Right-click here and choose Paste. No clipboard is used.\n" +
                    "Native menu = $native   Open = $open   Paste count = ${probe.count}\n" +
                    "Owner focused = ${window.isWindowFocused}   Focused at Paste = ${probe.focusedAtPaste}",
            )
        }
    }
}

internal class MenuSmokeActions(private val focused: () -> Boolean) : TextContextMenu.TextManager {
    var count by mutableIntStateOf(0)
        private set
    var focusedAtPaste by mutableStateOf<Boolean?>(null)
        private set
    override val selectedText = AnnotatedString("")
    override val cut: TextContextMenu.Action? = null
    override val copy: TextContextMenu.Action? = null
    override val selectAll: TextContextMenu.Action? = null
    override val paste = TextContextMenu.Action(enabled = true) {
        focusedAtPaste = focused()
        count++
    }

    override fun selectWordAtPositionIfNotAlreadySelected(offset: Offset) = Unit
}
