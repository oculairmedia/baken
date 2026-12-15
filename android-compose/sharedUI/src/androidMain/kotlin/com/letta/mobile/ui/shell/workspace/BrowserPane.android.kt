package com.letta.mobile.ui.shell.workspace

import com.letta.mobile.ui.browser.BrowserPaneControls
import com.letta.mobile.ui.browser.BrowserToolbarActions
import com.letta.mobile.ui.browser.BrowserToolbarState
import com.letta.mobile.ui.browser.isBrowserUrl

import android.annotation.SuppressLint
import android.graphics.Bitmap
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
                    // Dashboards run scripts in this separate profile, without a native plugin bridge.
                    settings.javaScriptEnabled = true
                    val client = BrowserPaneClient(controls)
                    webViewClient = client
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
        controls.bind(history, view.toolbarActions())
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
        refresh(view, view.url ?: url, controls.state.copy(isLoading = false))
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, receivedError: WebResourceError) {
        if (request.isForMainFrame) {
            refresh(view, state = controls.state.copy(isLoading = false, error = receivedError.description.toString()))
        }
    }
}

private fun WebView.toolbarActions() = BrowserToolbarActions(
    back = ::goBack,
    forward = ::goForward,
    reload = ::reload,
    stop = ::stopLoading,
    navigate = ::loadUrl,
)
