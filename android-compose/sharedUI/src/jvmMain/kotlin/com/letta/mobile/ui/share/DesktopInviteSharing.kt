package com.letta.mobile.ui.share

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import com.letta.mobile.ui.text.writePlainText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Shares an invite from the current window, using its clipboard when no share sheet takes it. */
@Composable
fun rememberDesktopInviteShareLauncher(scope: CoroutineScope, title: String): LinkShareLauncher {
    val clipboard = LocalClipboard.current
    return remember(clipboard, scope, title) {
        desktopInviteShareLauncher(NucleusShareSheet(), scope, title, clipboard)
    }
}

internal fun desktopInviteShareLauncher(
    sheet: OutgoingShareSheet,
    scope: CoroutineScope,
    title: String,
    clipboard: Clipboard,
): LinkShareLauncher = LinkShareLauncher(sheet, scope, title) { link ->
    scope.launch { clipboard.writePlainText(link) }
}
