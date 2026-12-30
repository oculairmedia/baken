package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.ui.browser.BrowserPaneControls
import ca.oculair.baken.ui.browser.BrowserToolbarActions
import ca.oculair.baken.ui.browser.BrowserToolbarState
import ca.oculair.baken.ui.browser.isBrowserUrl

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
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
internal actual fun BrowserPane(
    url: String,
    modifier: Modifier,
    onClose: (() -> Unit)?,
    controls: BrowserPaneControls,
    appMessage: ((String) -> Unit)?,
) {
    // IJsMessageHandler.handle receives a JsMessage, navigator, and reply callback, but no trusted
    // sender origin or frame. Do not register a page-message bridge for arbitrary web apps here.
    val state = rememberWebViewState(url) {
        desktopWebSettings.incognito = true
        desktopWebSettings.enableDevtools = false
    }
    val navigator = rememberWebViewNavigator(requestInterceptor = BrowserRequests)
    val toolbar = BrowserToolbarState(
        currentUrl = state.lastLoadedUrl.orEmpty().ifBlank { url },
        canGoBack = navigator.canGoBack,
        canGoForward = navigator.canGoForward,
        isLoading = state.isLoading,
        error = state.errorsForCurrentRequest.firstOrNull { it.isFromMainFrame }?.description,
    )
    val actions = rememberBrowserActions(navigator)
    SideEffect { controls.bind(toolbar, actions) }
    WebView(state = state, modifier = modifier, navigator = navigator)
}

@Composable
internal fun rememberBrowserActions(navigator: WebViewNavigator) = remember(navigator) {
    BrowserToolbarActions(
        back = navigator::navigateBack,
        forward = navigator::navigateForward,
        reload = navigator::reload,
        stop = navigator::stopLoading,
        navigate = { navigator.loadUrl(it) },
    )
}

private object BrowserRequests : RequestInterceptor {
    override fun onInterceptUrlRequest(request: WebRequest, navigator: WebViewNavigator): WebRequestInterceptResult =
        if (request.isForMainFrame && !isBrowserUrl(request.url)) WebRequestInterceptResult.Reject
        else WebRequestInterceptResult.Allow
}
