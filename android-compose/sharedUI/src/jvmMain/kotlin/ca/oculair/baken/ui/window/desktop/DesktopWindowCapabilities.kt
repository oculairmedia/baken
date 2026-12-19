package ca.oculair.baken.ui.window.desktop

import androidx.compose.runtime.Composable
import ca.oculair.baken.ui.share.ProvideDesktopInviteSharing
import ca.oculair.baken.ui.text.ProvideDesktopSpellcheck
import ca.oculair.baken.ui.window.ProvideDesktopFileDialogs

/** Binds capabilities that need the current Nucleus window or its text input composition. */
@Composable
fun DesktopWindowCapabilities(content: @Composable () -> Unit) {
    ProvideDesktopFileDialogs {
        ProvideDesktopInviteSharing {
            ProvideDesktopSpellcheck(content)
        }
    }
}
