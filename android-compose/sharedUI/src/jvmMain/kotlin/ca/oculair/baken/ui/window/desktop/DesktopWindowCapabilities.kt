package ca.oculair.baken.ui.window.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import ca.oculair.baken.ui.share.ProvideDesktopInviteSharing
import ca.oculair.baken.ui.text.ProvideDesktopSpellcheck
import ca.oculair.baken.ui.window.ProvideDesktopFileDialogs
import ca.oculair.baken.ui.window.LocalDesktopWindowOwner
import dev.nucleusframework.application.LocalNucleusWindow

/** Binds capabilities that need the current Nucleus window or its text input composition. */
@Composable
fun DesktopWindowCapabilities(content: @Composable () -> Unit) {
    if (remember { System.getProperty("letta.desktop.menuSmoke") == "1" }) {
        DesktopMenuSmoke()
        return
    }
    CompositionLocalProvider(LocalDesktopWindowOwner provides LocalNucleusWindow.current) {
        ProvideDesktopFileDialogs {
            ProvideDesktopInviteSharing {
                ProvideDesktopSpellcheck(content)
            }
        }
    }
}
