package ca.oculair.baken.ui.browser

import androidx.compose.runtime.staticCompositionLocalOf

/** Resolves the page independently of how the app was installed or placed. */
fun interface ShellAppPageSource {
    fun pageUrl(objectRef: String): String?
}

val LocalShellAppPageSource = staticCompositionLocalOf<ShellAppPageSource> {
    ShellAppPageSource { it.takeIf(::isBrowserUrl) }
}
