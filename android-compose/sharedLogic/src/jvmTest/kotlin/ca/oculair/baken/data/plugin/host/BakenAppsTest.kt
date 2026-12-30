package ca.oculair.baken.data.plugin.host

import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.identity.ToolCallScope
import ca.oculair.baken.data.controller.extras.verifiedToolCaller
import ca.oculair.baken.data.model.PluginId
import ca.oculair.baken.data.plugin.app.AppPackage
import ca.oculair.baken.data.plugin.tools.BakenApps
import ca.oculair.baken.data.plugin.app.appDocument
import ca.oculair.baken.data.plugin.view.PluginViewUnavailableException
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

    @Test
    fun ownerVeto() = fixture { rig ->
        val host = rig.runtime()
        val tool = BakenApps(host, setOf("agent-1"))
        repeat(3) { assertIs<ExternalToolResult.Success>(tool.invoke(request("install"), owner)) }
        assertIs<PluginHostResult.Done>(host.undo(id))
        assertEquals("1.0.2", host.state.value[id]?.version)
        assertIs<PluginHostResult.Refused>(host.undo(id))
        assertIs<ExternalToolResult.Error>(tool.invoke(request("undo"), owner))
        for (remove in listOf(false, true)) {
            if (remove) host.remove(id)
            tool.invoke(request("install"), owner)
            val plugin = requireNotNull(host.state.value[id])
            assertFalse(plugin.consented)
            host.consent(id, plugin.manifest.capabilities.toSet(), emptySet(), plugin.packageSha256)
            tool.invoke(request("install"), owner)
            assertTrue(requireNotNull(host.state.value[id]).consented)
        }
        host.close()
    }

    @Test
    fun switchedOffStaysOffForTheAgent() = fixture { rig ->
        for (off in listOf<suspend (PluginHostRuntime) -> Unit>({ it.disable(id) }, { it.disableAll() })) {
            val host = rig.runtime()
            host.start()
            val tool = BakenApps(host, setOf("agent-1"))
            tool.invoke(request("install"), owner)
            host.consent(id, host.plugin().manifest.capabilities.toSet(), emptySet(), host.plugin().packageSha256)
            assertIs<PluginHostResult.Done>(host.enable(id))
            off(host)
            for (action in listOf("install", "undo")) {
                assertIs<ExternalToolResult.Success>(tool.invoke(request(action), owner))
                assertFalse(host.plugin().state.advertises, action)
            }
            host.close()
        }
    }

    @Test
    fun switchingAllOffCoversAppsThatWereAlreadyOff() = fixture { rig ->
        val host = rig.runtime()
        host.start()
        val tool = BakenApps(host, setOf("agent-1"))
        tool.invoke(request("install"), owner)
        host.disable(id)
        host.consent(id, host.plugin().manifest.capabilities.toSet(), emptySet(), host.plugin().packageSha256)
        assertFalse(host.plugin().state.advertises)
        host.disableAll()
        assertIs<ExternalToolResult.Success>(tool.invoke(request("install"), owner))
        assertFalse(host.plugin().state.advertises)
        host.close()
        val restarted = rig.runtime()
        restarted.start()
        assertIs<ExternalToolResult.Success>(BakenApps(restarted, setOf("agent-1")).invoke(request("install"), owner))
        assertFalse(restarted.plugin().state.advertises)
        restarted.close()
    }

    @Test
    fun consentCoversOnlyTheReviewedPackage() = fixture { rig ->
        val host = rig.runtime()
        val tool = BakenApps(host, emptySet())
        tool.invoke(request("install"), owner)
        val reviewed = host.plugin()
        tool.invoke(request("install"), owner)
        val capabilities = reviewed.manifest.capabilities.toSet()
        assertIs<PluginHostResult.Refused>(host.consent(id, capabilities, emptySet(), reviewed.packageSha256))
        assertFalse(host.plugin().consented)
        assertIs<PluginHostResult.Done>(host.consent(id, capabilities, emptySet(), host.plugin().packageSha256))
        host.close()
    }

    private fun PluginHostRuntime.plugin() = requireNotNull(state.value[id])

    @Test
    fun literalAssets() {
        val html = """<script src="a.js"></script><script src="b.js"></script>""" +
            """<link rel="stylesheet" href="c.css"><script src="data.json"></script>"""
        val script = "const s = '\\$1\\\\';"
        val files = mapOf(
            "pages/index.html" to html, "pages/a.js" to script, "pages/b.js" to "ok",
            "pages/c.css" to "p{}", "pages/data.json" to "{}",
        )
        val pkg = AppPackage("Code", "map", files).build(id.value, 1)
        val output = requireNotNull(pkg.file("pages/index.html")).decodeToString()
        assertTrue(output.contains(script))
        assertTrue(output.contains("<style>p{}</style>"))
        assertTrue(output.contains("""<script type="application/json" id="data">{}</script>"""))
        val nested = files + ("pages/a.js" to """const s = '<script src="b.js"></script>';""")
        assertFailsWith<IllegalArgumentException> { AppPackage("Code", "map", nested).build(id.value, 1) }
    }

    @Test
    fun stalePage() = fixture { rig ->
        val host = rig.runtime()
        val tool = BakenApps(host, setOf("agent-1"))
        tool.invoke(request("install"), owner)
        val old = requireNotNull(host.state.value[id])
        val transport = object : PluginViewTransport by PluginViewTransport.Unavailable {
            override suspend fun readPage(page: PluginViewPageRef): ByteArray {
                tool.invoke(request("install"), owner)
                assertTrue(page.version != host.state.value[id]?.version)
                throw PluginViewUnavailableException("stale version")
            }
        }
        assertEquals(null, old.appDocument(transport))
        host.close()
    }

    @Test
    fun legacyAndCollision() = fixture { rig ->
        val store = PluginPackageStore(rig.pluginsDir)
        store.registryFile.toFile().writeText("""{"plugins":[]}""")
        val host = rig.runtime()
        host.start()
        assertTrue(host.state.value.apps.isEmpty())
        val tool = BakenApps(host, setOf("agent-1"))
        assertIs<ExternalToolResult.Success>(tool.invoke(request("install"), owner))
        assertIs<PluginHostResult.Refused>(host.install(PluginHostFixture.pkg(id = id.value)))
        host.close()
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
