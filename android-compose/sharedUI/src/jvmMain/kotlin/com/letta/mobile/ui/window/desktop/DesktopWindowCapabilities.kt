package com.letta.mobile.ui.window.desktop

import androidx.compose.runtime.Composable
import com.letta.mobile.ui.share.ProvideDesktopInviteSharing
import com.letta.mobile.ui.text.ProvideDesktopSpellcheck
import com.letta.mobile.ui.window.ProvideDesktopFileDialogs

/** Binds capabilities that need the current Nucleus window or its text input composition. */
@Composable
fun DesktopWindowCapabilities(content: @Composable () -> Unit) {
    ProvideDesktopFileDialogs {
        ProvideDesktopInviteSharing {
            ProvideDesktopSpellcheck(content)
        }
    }
}
