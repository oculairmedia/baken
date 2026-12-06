package com.letta.mobile.ui.shell.workspace

import android.annotation.SuppressLint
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
internal actual fun BrowserPane(url: String, modifier: Modifier, onClose: (() -> Unit)?) {
    key(url) {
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
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            !isBrowserUrl(request.url.toString())
                    }
                    navigation.attach(this, url)
                }
            },
            modifier = modifier,
            onRelease = navigation::release,
        )
    }
}
