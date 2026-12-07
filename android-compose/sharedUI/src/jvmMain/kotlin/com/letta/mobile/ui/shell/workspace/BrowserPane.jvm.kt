package com.letta.mobile.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nucleusframework.webview.request.RequestInterceptor
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewState

internal actual fun browserPaneSupported(): Boolean = true

@Composable
internal actual fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?) {
    val state = rememberWebViewState(url) {
        desktopWebSettings.incognito = true
        desktopWebSettings.enableDevtools = false
    }
    WebView(state = state, modifier = modifier, navigator = rememberWebViewNavigator(requestInterceptor = BrowserRequests))
}

private object BrowserRequests : RequestInterceptor {
    override fun onInterceptUrlRequest(request: WebRequest, navigator: WebViewNavigator): WebRequestInterceptResult =
        if (request.isForMainFrame && !isBrowserUrl(request.url)) WebRequestInterceptResult.Reject
        else WebRequestInterceptResult.Allow
}

@Composable
internal actual fun rememberBrowserShare(): ((String) -> Unit)? = null
