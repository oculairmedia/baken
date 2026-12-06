package com.letta.mobile.ui.shell.workspace

import android.os.Bundle
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import com.letta.mobile.ui.host.SystemBackHandler

/** Pairs the AndroidView's WebView lifetime with the active pane's Back and saved state. */
internal class BrowserPaneNavigation {
    private var view: WebView? = null
    private var restored: Bundle? = null

    @Composable
    fun Bind(onClose: (() -> Unit)?) {
        val registry = LocalSaveableStateRegistry.current
        val key = currentCompositeKeyHashCode.toString()
        remember(registry, key) {
            restored = registry?.consumeRestored(key) as? Bundle
        }
        DisposableEffect(registry, key) {
            val entry = registry?.registerProvider(key) {
                view?.let { webView -> Bundle().takeIf { webView.saveState(it) != null } } ?: restored
            }
            onDispose { entry?.unregister() }
        }
        SystemBackHandler(enabled = onClose != null) {
            val webView = view
            if (webView != null && onClose != null) {
                handleBrowserPaneBack(webView::canGoBack, webView::goBack, onClose)
            }
        }
    }

    fun attach(webView: WebView, url: String) {
        view = webView
        val saved = restored
        restored = null
        if (saved == null || webView.restoreState(saved) == null) webView.loadUrl(url)
    }

    fun release(webView: WebView) {
        if (view === webView) view = null
        webView.destroy()
    }
}

internal fun handleBrowserPaneBack(canGoBack: () -> Boolean, goBack: () -> Unit, close: () -> Unit) {
    if (canGoBack()) goBack() else close()
}
