package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import dev.nucleusframework.menu.macos.NativeKeyShortcut
import dev.nucleusframework.menu.macos.NativeMenuBar

/** Live shell actions exposed through the macOS application menu. */
class DesktopApplicationMenuActions(
    internal val onOpenSettings: () -> Unit,
    internal val onCheckForUpdates: () -> Unit,
    internal val onNewConversation: () -> Unit,
    internal val onQuickQuery: () -> Unit,
    internal val onQuit: () -> Unit,
)

private val LocalApplicationMenu = staticCompositionLocalOf<DesktopApplicationMenuOwner?> { null }

/** Owns the menu above the window lifecycle, so hiding the main window keeps its commands available. */
@Composable
fun DesktopApplicationMenu(appName: String, content: @Composable () -> Unit) {
    val owner = remember { DesktopApplicationMenuOwner() }
    val enabled = owner.isBound
    NativeMenuBar {
        Menu(appName) {
            Item("Settings…", enabled = enabled, shortcut = NativeKeyShortcut(",")) { owner.actions?.onOpenSettings?.invoke() }
            Item("Check for Updates…", enabled = enabled) { owner.actions?.onCheckForUpdates?.invoke() }
            Separator()
            Item("Quit $appName", enabled = enabled, shortcut = NativeKeyShortcut("q")) { owner.actions?.onQuit?.invoke() }
        }
        Menu("File") {
            Item("New Conversation", enabled = enabled, shortcut = NativeKeyShortcut("n")) {
                owner.actions?.onNewConversation?.invoke()
            }
            // Cmd+K is the shell's existing Search command.
            Item("Quick Query", enabled = enabled) { owner.actions?.onQuickQuery?.invoke() }
        }
        MenuWindow("Window")
        MenuHelp("Help")
    }
    CompositionLocalProvider(LocalApplicationMenu provides owner, content = content)
}

/** Binds current shell actions for the lifetime of the shell composition. */
@Composable
fun BindDesktopApplicationMenu(actions: DesktopApplicationMenuActions) {
    val owner = LocalApplicationMenu.current ?: return
    val latest = rememberUpdatedState(actions)
    DisposableEffect(owner) {
        val unbind = owner.bind { latest.value }
        onDispose(unbind)
    }
}

internal class DesktopApplicationMenuOwner {
    private var active by mutableStateOf<(() -> DesktopApplicationMenuActions)?>(null)

    val isBound: Boolean get() = active != null
    val actions: DesktopApplicationMenuActions? get() = active?.invoke()

    fun bind(provider: () -> DesktopApplicationMenuActions): () -> Unit {
        active = provider
        return { if (active === provider) active = null }
    }
}
