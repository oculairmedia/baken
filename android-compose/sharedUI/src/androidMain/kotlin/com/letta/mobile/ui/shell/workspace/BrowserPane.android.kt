package com.letta.mobile.ui.shell.workspace

import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal actual fun browserPaneSupported(): Boolean =
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

@Composable
internal actual fun BrowserPane(url: String, modifier: Modifier) {
    key(url) {
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    WebViewCompat.setProfile(this, "shell-browser")
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            !isBrowserUrl(request.url.toString())
                    }
                    loadUrl(url)
                }
            },
            modifier = modifier,
            onRelease = { it.destroy() },
        )
    }
}
