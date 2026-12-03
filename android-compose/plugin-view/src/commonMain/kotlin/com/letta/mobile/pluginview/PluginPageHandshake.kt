package com.letta.mobile.pluginview

/**
 * The page's end of a host's message channel, the same on every host that hands the page a
 * `MessagePort`: `window.__lettaViewPost` queues until the host's handshake (carrying a per-view
 * nonce) arrives with the port, then posts on it; what the host sends goes to
 * `window.__lettaViewReceive`. The handshake event stops at the channel script, so the page never
 * sees it, and a frame inside the page cannot take the channel over without the nonce.
 */
object PluginPageHandshake {
    private const val PREFIX = "lcp-view/1:"

    fun handshake(nonce: String): String = PREFIX + nonce

    /** The channel script [PluginPageDocument.compose] puts first in the page for [nonce]. */
    fun channelScript(nonce: String): String =
        "(function(w){var p=null,q=[],k=\"" + handshake(nonce) + "\";" +
            "w.__lettaViewPost=function(t){p?p.postMessage(t):q.push(t)};" +
            "w.addEventListener(\"message\",function(e){if(p||e.data!==k||!e.ports||!e.ports.length)return;" +
            "e.stopImmediatePropagation();p=e.ports[0];p.onmessage=function(m){w.__lettaViewReceive(m.data)};" +
            "q.splice(0).forEach(function(t){p.postMessage(t)})},true)})(window);"
}
