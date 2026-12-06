package com.letta.mobile.ui.share

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalClipboard
import com.letta.mobile.ui.share.anchor.LocalInviteShareAnchor
import com.letta.mobile.ui.text.writePlainText
import dev.nucleusframework.application.LocalNucleusWindow
import dev.nucleusframework.application.share
import dev.nucleusframework.application.shareAnchor
import dev.nucleusframework.share.ShareAnchor
import dev.nucleusframework.share.ShareSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val LocalDesktopShareSheet = staticCompositionLocalOf<OutgoingShareSheet?> { null }

private class InviteAnchor {
    var value: ShareAnchor? = null
}

/** Binds native sharing to the current window and positions the picker at the invite button. */
@Composable
internal fun ProvideDesktopInviteSharing(content: @Composable () -> Unit) {
    val window = LocalNucleusWindow.current
    val density = LocalDensity.current
    val anchor = remember(window) { InviteAnchor() }
    val sheet = remember(window, anchor) {
        NucleusShareSheet(supported = { ShareSheet.isSupported }) { request ->
            window.share(request = request, anchor = anchor.value)
        }
    }
    CompositionLocalProvider(
        LocalDesktopShareSheet provides sheet,
        LocalInviteShareAnchor provides Modifier.onGloballyPositioned { anchor.value = it.shareAnchor(density) },
        content = content,
    )
}

/** Shares an invite from the current window, using its clipboard when no share sheet takes it. */
@Composable
fun rememberDesktopInviteShareLauncher(scope: CoroutineScope, title: String): LinkShareLauncher {
    val clipboard = LocalClipboard.current
    val sheet = LocalDesktopShareSheet.current ?: remember { NucleusShareSheet() }
    return remember(clipboard, scope, title, sheet) {
        desktopInviteShareLauncher(sheet, scope, title, clipboard)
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
