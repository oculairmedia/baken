@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package ca.oculair.baken.ui.shell.workspace

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import ca.oculair.baken.ui.host.LettaResizableSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BrowserPaneDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun dashboardUpdatesDomWithoutPluginBridgeOrLocalAccess() {
        assumeTrue(compose.runOnIdle { browserPaneSupported() })
        compose.setContent {
            LettaResizableSheet("Resize browser", onDismiss = { error("Unexpected dismissal") }) {
                BrowserPane("about:blank", Modifier.fillMaxSize(), onClose = null)
            }
        }
        val web = compose.runOnIdle {
            requireNotNull(compose.activity.window.decorView.findWebView()).also {
                assertTrue("Dashboard JavaScript is disabled", it.settings.javaScriptEnabled)
                assertFalse(it.settings.allowFileAccess)
                assertFalse(it.settings.allowContentAccess)
                it.loadDataWithBaseURL("https://dashboard.invalid/", HTML, "text/html", "UTF-8", null)
            }
        }
        compose.waitUntil(10_000) { evaluate(web, "Boolean(document.getElementById('refresh'))") == "true" }
        assertEquals("\"ready\"", evaluate(web, "document.getElementById('status').textContent"))
        evaluate(web, "document.getElementById('refresh').click()")
        assertEquals("\"updated\"", evaluate(web, "document.getElementById('status').textContent"))
        verifyResize(web)
        assertEquals("true", evaluate(web, NO_PLUGIN_BRIDGE))
        for (storage in listOf("localStorage", "sessionStorage")) {
            val probe = """
                (() => {
                    $storage.setItem('listing-test', 'ready');
                    const value = $storage.getItem('listing-test');
                    $storage.removeItem('listing-test');
                    return value;
                })()
            """.trimIndent()
            assertEquals(storage, "\"ready\"", evaluate(web, probe))
        }
    }

    private fun verifyResize(web: WebView) {
        val initialHeight = compose.runOnIdle { web.height }
        val handle = compose.onNodeWithContentDescription("Resize browser")
        for (direction in listOf(-1, 1)) {
            val before = compose.runOnIdle { web.height }
            handle.performTouchInput { swipe(center, center + Offset(0f, direction * initialHeight / 4f)) }
            compose.waitUntil(5_000) { (before - web.height) * direction > 0 }
            compose.runOnIdle { assertSame(web, compose.activity.window.decorView.findWebView()) }
            assertEquals("\"updated\"", evaluate(web, "document.getElementById('status').textContent"))
        }
    }

    private fun evaluate(web: WebView, script: String): String? {
        val result = ArrayBlockingQueue<String>(1)
        compose.runOnIdle { web.evaluateJavascript(script) { result.offer(it) } }
        return result.poll(2, TimeUnit.SECONDS)
    }

    private fun View.findWebView(): WebView? {
        if (this is WebView) return this
        if (this !is ViewGroup) return null
        return (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findWebView() }
    }

    private companion object {
        val HTML = """
            <button id="refresh">Refresh</button><output id="status">ready</output>
            <script>
                document.getElementById('refresh').onclick = function () {
                    document.getElementById('status').textContent = 'updated';
                };
            </script>
        """.trimIndent()
        const val NO_PLUGIN_BRIDGE = "typeof window.lettaView === 'undefined' && " +
            "typeof window.__lettaViewPost === 'undefined' && typeof window.__lettaHost === 'undefined'"
    }
}
