package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisibilityBrowserTest {
    @Test
    fun toggleAndUndoRequireConfirmedFlag() = runTest {
        val browser = VisibilityBrowser { _, _, body -> AdminRpcResponse("1", true, Json.parseToJsonElement(checkNotNull(body))) }
        browser.change("chat", true)
        assertEquals(true, browser.overrides["chat"])
        val (id, previous) = checkNotNull(browser.changed)
        browser.change(id, previous, undo = true)
        assertEquals(false, browser.overrides[id])
        assertNull(browser.changed)
        val ignored = VisibilityBrowser { _, _, _ -> AdminRpcResponse("2", true, Json.parseToJsonElement("{}")) }
        ignored.change("chat", true)
        assertTrue(ignored.failed && ignored.overrides.isEmpty())
    }

    @Test
    fun optInUsesRawPageCursorEvenWhenLastOwnerMissing() = runTest {
        val calls = mutableListOf<String>()
        val browser = VisibilityBrowser { _, _, body ->
            calls += checkNotNull(body)
            val page = if (calls.size == 1) List(40) { Json.parseToJsonElement("""{"id":"$it"}""") } else emptyList()
            AdminRpcResponse("1", true, JsonArray(page))
        }
        assertTrue(calls.isEmpty())
        browser.more("")
        assertEquals("39", browser.after)
        browser.more("")
        assertTrue(calls.last().contains(""""after":"39""""))
        assertNull(browser.after)
    }

    @Test
    fun onlyHiddenAndNoLateAnswer() = runTest {
        lateinit var browser: VisibilityBrowser
        var stale = false
        browser = VisibilityBrowser { _, _, _ ->
            if (stale) browser.reset()
            val rows = Json.parseToJsonElement("""[{"id":"a","agent_id":"x"},{"id":"b","agent_id":"x","hidden":true}]""")
            AdminRpcResponse("1", true, rows)
        }
        browser.more("")
        assertEquals(listOf("b"), browser.rows.map { it.id.value })
        stale = true
        browser.more("old")
        assertTrue(browser.rows.isEmpty())
    }

    @Test
    fun visibilityMenuEntry() {
        assertEquals("Make visible", visibilityMenu("Make visible", true) {}.single().label)
    }
}
