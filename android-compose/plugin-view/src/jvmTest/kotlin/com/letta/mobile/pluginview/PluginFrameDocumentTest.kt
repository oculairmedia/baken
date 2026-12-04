package com.letta.mobile.pluginview

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The host document a desktop WebView loads for a plugin page. */
class PluginFrameDocumentTest {
    private val page = "<html><head><title>t</title></head><body><script>var s='</script>';</script></body></html>"

    @Test
    fun thePageRunsInAScriptsOnlySandboxedFrame() {
        val document = PluginFrameDocument.compose(page, "nonce-1") { html, channel -> "$channel|$html" }
        assertTrue("<iframe id=\"p\" sandbox=\"allow-scripts\"" in document, document)
        assertFalse("allow-same-origin" in document)
        assertFalse("allow-popups" in document)
        assertFalse("allow-top-navigation" in document)
    }

    @Test
    fun thePageCannotCloseTheHostScript() {
        val document = PluginFrameDocument.compose(page, "nonce-1") { html, channel -> "$channel|$html" }
        val script = document.substringAfter("<script>").substringBeforeLast("</script>")
        assertFalse("</script" in script, "the frame's srcdoc must not end the host script early")
    }

    @Test
    fun theFrameCarriesTheChannelScriptForTheNonceAndTheHandshakeMatches() {
        val document = PluginFrameDocument.compose(page, "nonce-1") { html, channel -> "$channel|$html" }
        assertTrue(PluginPageHandshake.handshake("nonce-1") in document)
        val srcdoc = document.substringAfter("f.srcdoc=").substringBefore(";})();</script>")
        val decoded = Json.decodeFromString<String>(srcdoc.replace("<\\/", "</"))
        assertEquals(PluginPageHandshake.channelScript("nonce-1") + "|" + page, decoded)
    }

    @Test
    fun aDeliveryIsAStringLiteralNeverCode() {
        val script = PluginFrameDocument.deliveryScript("""{"a":"</script> \"x"}""")
        assertTrue(script.startsWith("window.__lettaDeliver&&window.__lettaDeliver(\""), script)
        assertEquals("""{"a":"</script> \"x"}""", Json.decodeFromString<String>(script.substringAfter("(").substringBeforeLast(")")))
    }
}
