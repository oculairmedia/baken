package ca.oculair.baken.data.plugin.host

import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.identity.ToolCallScope
import ca.oculair.baken.data.controller.extras.verifiedToolCaller
import ca.oculair.baken.data.model.PluginId
import ca.oculair.baken.data.plugin.app.AppPackage
import ca.oculair.baken.data.plugin.tools.BakenApps
import ca.oculair.baken.data.plugin.app.appDocument
import ca.oculair.baken.data.plugin.view.PluginViewPageRef
import ca.oculair.baken.data.plugin.view.PluginViewTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BakenAppsTest {
    private val owner = verifiedToolCaller(ToolCallScope("agent-1"))
    private val id = PluginId("app.code")

    @Test
    fun codeMapUpdateAndUndoAfterRestart() = fixture { rig ->
        val runtime = rig.runtime()
        runtime.start()
        val tool = BakenApps(runtime, setOf("agent-1"))
        val scripts = listOf("index.html", "data.js").associate { name ->
            "pages/$name" to requireNotNull(javaClass.getResource("/app-code/$name")).readText()
        }
        assertIs<ExternalToolResult.Success>(tool.invoke(request("install", scripts), owner))
        val transport = object : PluginViewTransport by PluginViewTransport.Unavailable {
            override suspend fun readPage(page: PluginViewPageRef) = PluginViewCalls(runtime).page(id, page.pageId, page.version).bytes
        }
        val document = requireNotNull(runtime.state.value[id]?.appDocument(transport))
        assertIs<ExternalToolResult.Success>(tool.invoke(request("install"), owner))
        assertTrue(document.html.contains(scripts.getValue("pages/data.js")))
        runtime.close()
        val restarted = rig.runtime()
        restarted.start()
        val again = BakenApps(restarted, setOf("agent-1"))
        for (action in listOf("undo", "remove", "undo")) {
            assertIs<ExternalToolResult.Success>(again.invoke(request(action), owner))
            assertEquals(if (action == "remove") null else document.id.version, restarted.state.value[id]?.version)
        }
        restarted.close()
    }

    @Test
    fun concurrentCallsAndForeignOwner() = fixture { rig ->
        val host = rig.runtime()
        val tool = BakenApps(host, emptySet())
        assertIs<ExternalToolResult.Error>(tool.invoke(request("install"), "agent-1"))
        List(2) { async(Dispatchers.Default) { tool.invoke(request("install"), owner) } }.awaitAll().forEach {
            assertIs<ExternalToolResult.Success>(it)
        }
        assertEquals(2, host.state.value.apps.getValue(id.value).revision)
        assertFalse(requireNotNull(host.state.value[id]).consented)
        val other = verifiedToolCaller(ToolCallScope("agent-2"))
        assertIs<ExternalToolResult.Error>(tool.invoke(request("remove"), other))
        host.close()
    }

    @Test
    fun unpackWithoutRegistryCommitIsInvisible() = fixture { rig ->
        val app = AppPackage("Code", "map", mapOf("pages/index.html" to "old"))
        PluginPackageStore(rig.pluginsDir).unpack(app.build(id.value, 1))
        val host = rig.runtime()
        host.start()
        assertTrue(host.state.value.plugins.isEmpty())
        val tool = BakenApps(host, setOf("agent-1"))
        assertIs<ExternalToolResult.Success>(tool.invoke(request("install"), owner))
        assertIs<ExternalToolResult.Success>(tool.invoke(request("undo"), owner))
        assertTrue(host.state.value.plugins.isEmpty())
        host.close()
    }

    @Test
    fun unsafeFilesRejected() {
        for (path in listOf("pages/../escape.js", "/pages/script.js", "pages/run.exe")) {
            val files = mapOf("pages/index.html" to "hello", path to "bad")
            assertFailsWith<IllegalArgumentException> { AppPackage("Code", "map", files).build(id.value, 1) }
        }
        val large = mapOf("pages/index.html" to "x".repeat(2097153))
        assertFailsWith<IllegalArgumentException> { AppPackage("Code", "map", large).build(id.value, 1) }
    }

    private fun request(action: String, files: Map<String, String> = mapOf("pages/index.html" to "new")) = buildJsonObject {
        put("action", action)
        put("id", "code")
        if (action == "install") {
            put("title", "Code")
            put("icon", "map")
            put("files", JsonObject(files.mapValues { JsonPrimitive(it.value) }))
        }
    }

    private fun fixture(block: suspend kotlinx.coroutines.CoroutineScope.(PluginHostFixture) -> Unit) = runBlocking {
        val rig = PluginHostFixture()
        try {
            block(rig)
        } finally {
            rig.close()
        }
    }
}
