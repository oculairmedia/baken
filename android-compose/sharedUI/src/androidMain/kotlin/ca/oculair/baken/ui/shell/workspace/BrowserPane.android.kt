package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.ui.browser.BrowserPaneControls
import ca.oculair.baken.ui.browser.BrowserToolbarActions
import ca.oculair.baken.ui.browser.BrowserToolbarState
import ca.oculair.baken.ui.browser.isBrowserUrl

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal actual fun browserPaneSupported(): Boolean =
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal actual fun BrowserPane(
    url: String,
    modifier: Modifier,
    onClose: (() -> Unit)?,
    controls: BrowserPaneControls,
    appMessage: ((String) -> Unit)?,
) {
    key(url, controls) {
        val navigation = remember { BrowserPaneNavigation() }
        navigation.Bind(onClose)
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    WebViewCompat.setProfile(this, "shell-browser")
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    // Listing and consent scripts need origin storage inside this isolated profile.
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    val client = BrowserPaneClient(controls)
                    webViewClient = client
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            client.progressChanged(view, newProgress)
                        }
                    }
                    if (appMessage != null) installAppMessageListener(this, url, appMessage)
                    navigation.attach(this, url)
                    client.refresh(this)
                }
            },
            modifier = modifier,
            onRelease = navigation::release,
        )
    }
}

private class BrowserPaneClient(private val controls: BrowserPaneControls) : WebViewClient() {
    fun refresh(view: WebView, url: String? = view.url, state: BrowserToolbarState = controls.state) {
        val history = state.withBrowserHistory(url ?: view.url, view.canGoBack(), view.canGoForward())
        controls.bind(history, view.toolbarActions {
            view.stopLoading()
            val stopped = controls.state.withBrowserProgress(view.progress, stopped = true)
            refresh(view, stopped.currentUrl, stopped)
        })
    }

    fun progressChanged(view: WebView, progress: Int) {
        val previous = controls.state
        // A queued completion must not finish a newer document that has already started.
        val updated = previous.withBrowserProgress(minOf(progress, view.progress))
        if (updated != previous) refresh(view, updated.currentUrl, updated)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !isBrowserUrl(request.url.toString())

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        refresh(view, url, BrowserToolbarState(isLoading = true))
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        refresh(view, url)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        // Chromium can finish a fragment navigation while the original document is still loading.
        refresh(view, view.url ?: url, controls.state.withBrowserProgress(view.progress))
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, receivedError: WebResourceError) {
        if (request.isForMainFrame) {
            refresh(view, state = controls.state.copy(isLoading = false, error = receivedError.description.toString()))
        }
    }
}

private fun WebView.toolbarActions(stop: () -> Unit) = BrowserToolbarActions(
    back = ::goBack,
    forward = ::goForward,
    reload = ::reload,
    stop = stop,
    navigate = ::loadUrl,
)

private fun installAppMessageListener(view: WebView, url: String, onMessage: (String) -> Unit) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
    val uri = android.net.Uri.parse(url)
    val scheme = uri.scheme?.lowercase() ?: return
    val host = uri.host ?: return
    if (scheme !in setOf("http", "https") || uri.userInfo != null) return
    val port = uri.port.takeIf { it != -1 }?.let { ":$it" }.orEmpty()
    WebViewCompat.addWebMessageListener(view, "BakenApp", setOf("$scheme://$host$port")) { _, message, _, main, _ ->
        if (main && message.type == androidx.webkit.WebMessageCompat.TYPE_STRING) message.data?.let(onMessage)
    }
}
