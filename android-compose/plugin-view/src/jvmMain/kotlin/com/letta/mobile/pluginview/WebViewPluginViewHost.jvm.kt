package com.letta.mobile.pluginview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import com.letta.mobile.ui.canvas.plugin.PluginViewHost
import com.letta.mobile.ui.canvas.plugin.PluginViewSession
import dev.nucleusframework.webview.jsbridge.IJsMessageHandler
import dev.nucleusframework.webview.jsbridge.JsMessage
import dev.nucleusframework.webview.jsbridge.rememberWebViewJsBridge
import dev.nucleusframework.webview.request.RequestInterceptor
import dev.nucleusframework.webview.request.WebRequest
import dev.nucleusframework.webview.request.WebRequestInterceptResult
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewNavigator
import dev.nucleusframework.webview.web.rememberWebViewStateWithHTMLData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom
import com.letta.mobile.data.plugin.view.ViewBridgeState

/**
 * The desktop [PluginViewHost]: each live element is a Nucleus WebView (WebView2, WKWebView or
 * WebKitGTK, embedded in the window through `NativeView`). A page that cannot be read, never sends
 * `view.ready`, or whose engine does not come up hands the element back to its fallback card.
 * Teardown runs in [scope], the window's, so it finishes after the board that removed the element.
 *
 * The engine cannot serve the page under its policy's response headers or show the host every
 * request, so the page runs in a sandboxed frame of a host document instead ([PluginFrameDocument]).
 */
class WebViewPluginViewHost(private val scope: CoroutineScope) : PluginViewHost {
    @Composable
    override fun View(session: PluginViewSession, modifier: Modifier, onFailure: (reason: String) -> Unit) {
        val failure by rememberUpdatedState(onFailure)
        val document by produceState<PageLoad>(PageLoad.Reading, session) { value = readPage(session) }
        when (val loaded = document) {
            PageLoad.Reading -> Unit
            is PageLoad.Failed -> LaunchedEffect(loaded) { failure(loaded.reason) }
            is PageLoad.Ready -> LivePage(session, loaded.html, modifier) { reason -> failure(reason) }
        }
    }

    @Composable
    private fun LivePage(session: PluginViewSession, html: String, modifier: Modifier, onFailure: (String) -> Unit) {
        val live = remember(session) { LiveWebView(session, scope, onFailure) }
        val state = rememberWebViewStateWithHTMLData(data = html)
        remember(state) {
            state.webSettings.isJavaScriptEnabled = true
            state.webSettings.desktopWebSettings.incognito = true
            state.webSettings.desktopWebSettings.enableDevtools = false
            true
        }
        val navigator = rememberWebViewNavigator(requestInterceptor = StayOnPage)
        val bridge = rememberWebViewJsBridge(navigator)
        remember(bridge, live) {
            bridge.register(live.postHandler)
            true
        }
        LaunchedEffect(live, navigator) { live.deliverTo(navigator) }
        WebView(state = state, modifier = modifier, navigator = navigator, webViewJsBridge = bridge)
    }

    private suspend fun readPage(session: PluginViewSession): PageLoad {
        val bytes = runCatching { session.readPage() }.getOrElse { error ->
            if (error is CancellationException) throw error
            return PageLoad.Failed("the page could not be read: ${error.message ?: error::class.simpleName}")
        }
        val nonce = PluginFrameDocument.newNonce()
        return PageLoad.Ready(PluginFrameDocument.compose(bytes.decodeToString(), nonce) { page, channel ->
            PluginPageDocument.compose(page, session.spec, channel)
        })
    }

    private sealed interface PageLoad {
        data object Reading : PageLoad

        data class Failed(val reason: String) : PageLoad

        data class Ready(val html: String) : PageLoad
    }

    private object StayOnPage : RequestInterceptor {
        override fun onInterceptUrlRequest(request: WebRequest, navigator: WebViewNavigator): WebRequestInterceptResult =
            WebRequestInterceptResult.Reject
    }
}

/**
 * One element's bridge on the desktop: the page posts through the host document to [postHandler],
 * the bridge's answers reach the page through [deliverTo], `view.ready` has [READY_TIMEOUT_MS], and
 * leaving the composition tears the bridge down in [scope]. The engine itself is released by the
 * WebView when it leaves the composition.
 */
internal class LiveWebView(
    private val session: PluginViewSession,
    private val scope: CoroutineScope,
    private val onFailure: (String) -> Unit,
) : RememberObserver {
    private var jobs: List<Job> = emptyList()

    @Volatile
    private var closed = false

    val postHandler: IJsMessageHandler = object : IJsMessageHandler {
        override fun methodName(): String = PluginFrameDocument.POST_METHOD

        override fun handle(message: JsMessage, navigator: WebViewNavigator?, callback: (String) -> Unit) {
            if (!closed) session.page.postFromPage(message.params)
        }
    }

    /** Hands every message the bridge sends to the page, in order, until the view closes. */
    suspend fun deliverTo(navigator: WebViewNavigator) {
        session.page.toPage.collect { json -> navigator.evaluateJavaScript(PluginFrameDocument.deliveryScript(json)) }
    }

    override fun onRemembered() {
        if (jobs.isNotEmpty() || closed) return
        jobs = listOf(
            scope.launch { session.bridge.run() },
            scope.launch {
                val settled = withTimeoutOrNull(READY_TIMEOUT_MS) { session.bridge.state.first { it != ViewBridgeState.AWAITING_READY } }
                if (settled == null && !closed) onFailure(STALLED)
            },
        )
    }

    override fun onForgotten() = close()

    override fun onAbandoned() = close()

    private fun close() {
        if (closed) return
        closed = true
        if (!scope.isActive) return release()
        scope.launch {
            try {
                withContext(NonCancellable) { session.bridge.teardown(REASON_REMOVED) }
            } finally {
                release()
            }
        }
    }

    private fun release() {
        session.page.close()
        jobs.forEach(Job::cancel)
    }

    companion object {
        const val READY_TIMEOUT_MS: Long = 15_000L
        const val STALLED: String = "the page did not start"
        const val REASON_REMOVED: String = "closed"
    }
}

/**
 * The document a desktop WebView loads for one plugin page. The page itself goes into a frame
 * with `sandbox="allow-scripts"` (an opaque origin: no cookies, storage, popups, downloads or
 * navigation of the host document) as [PluginPageDocument] composes it, its CSP `<meta>` first.
 * The host document owns a message channel: the page's end is handed to the frame with a
 * per-view nonce once it loads ([PluginPageChannel]), and what arrives on the host's end goes to
 * the native bridge's [POST_METHOD]; [deliveryScript] sends the bridge's answers back down it.
 */
internal object PluginFrameDocument {
    const val POST_METHOD: String = "lettaViewPost"
    private const val NONCE_BYTES = 16
    private const val BYTE_MASK = 0xFF
    private const val HEX = 16

    /** The host document for [html], its channel keyed by [nonce]; [composePage] puts the page's CSP and channel script in. */
    fun compose(html: String, nonce: String, composePage: (html: String, channelScript: String) -> String): String {
        val page = composePage(html, PluginPageHandshake.channelScript(nonce))
        val handshake = scriptString(PluginPageHandshake.handshake(nonce))
        return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"referrer\" content=\"no-referrer\">" +
            "<style>html,body,iframe{margin:0;padding:0;border:0;width:100%;height:100%;display:block;overflow:hidden}</style>" +
            "</head><body><iframe id=\"p\" sandbox=\"allow-scripts\" referrerpolicy=\"no-referrer\"></iframe><script>(function(){" +
            "var f=document.getElementById('p'),c=new MessageChannel();" +
            "c.port1.onmessage=function(m){window.kmpJsBridge.callNative('" + POST_METHOD + "',String(m.data))};" +
            "window.__lettaDeliver=function(t){c.port1.postMessage(t)};" +
            "f.addEventListener('load',function(){f.contentWindow.postMessage(" + handshake + ",'*',[c.port2])},{once:true});" +
            "f.srcdoc=" + scriptString(page) + ";})();</script></body></html>"
    }

    /** A fresh per-view nonce: 16 random bytes as hex. */
    fun newNonce(): String {
        val bytes = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        return bytes.joinToString("") { (it.toInt() and BYTE_MASK).toString(HEX).padStart(2, '0') }
    }

    /** [text] as a JS string literal that cannot end the script element it sits in. */
    private fun scriptString(text: String): String = JsonPrimitive(text).toString().replace("</", "<\\/")
    /** The script that hands [json] to the page, as a JS string literal (never evaluated as code). */
    fun deliveryScript(json: String): String = "window.__lettaDeliver&&window.__lettaDeliver(" + JsonPrimitive(json).toString() + ");"
}
