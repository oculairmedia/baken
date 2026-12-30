package ca.oculair.baken.cli.commands

import ca.oculair.baken.data.canvas.CanvasRelayHost
import ca.oculair.baken.data.canvas.HostCanvasBackend
import ca.oculair.baken.data.canvas.InMemoryCanvasRelayStore
import ca.oculair.baken.data.canvas.InMemoryHostCanvasDirectory
import ca.oculair.baken.data.canvas.plugin.PluginKindCatalog
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.plugin.PluginActionTools
import ca.oculair.baken.data.plugin.host.LateBoundPluginKinds
import ca.oculair.baken.data.storage.InMemoryAssetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** serve-iroh's plugin host wiring (letta-mobile-cdgpr.6): `--plugins=off` is the global kill switch. */
class PluginHostWiringTest {
    @Test
    fun appAgentListRejectsTheEntireMalformedSetting() {
        for (value in listOf(null, "", "one,", "one, two", "*,two")) {
            assertTrue(PluginHostFlags(appAgents = value).allowedAgents.isEmpty())
        }
        assertEquals(setOf("one", "two"), PluginHostFlags(appAgents = "one,two").allowedAgents)
    }

    private fun canvas(): PluginHostCanvas {
        val store = InMemoryCanvasRelayStore()
        val kinds = LateBoundPluginKinds()
        val backend = HostCanvasBackend(CanvasRelayHost(store, hostId = { "host-1" }), store, InMemoryHostCanvasDirectory(), kinds = kinds)
        return PluginHostCanvas(backend, InMemoryAssetStore(), kinds)
    }

    private fun withScope(block: suspend (CoroutineScope, Path) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dir = Files.createTempDirectory("plugins-wiring")
        try {
            block(scope, dir)
        } finally {
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun pluginsOffConstructsNothingAndPublishesNoTools() = withScope { scope, dir ->
        val canvas = canvas()
        val registry = ExternalToolRegistry.factoryDefault()
        val pluginsDir = dir.resolve("plugins")
        val runtime = startPluginHost(PluginHostFlags(PluginHostFlags.OFF, pluginsDir.toString()), canvas, registry, scope)
        assertNull(runtime)
        assertFalse(registry.removeSource(PluginActionTools.SOURCE_ID), "no plugin tool source is registered")
        assertSame(PluginKindCatalog.Empty, canvas.kinds.target)
        assertFalse(Files.exists(pluginsDir), "the plugins dir is not touched")
    }

    @Test
    fun pluginsOnStartsTheRuntimeAndRegistersItsToolSource() = withScope { scope, dir ->
        val canvas = canvas()
        val registry = ExternalToolRegistry.factoryDefault()
        val runtime = startPluginHost(PluginHostFlags(PluginHostFlags.ON, dir.toString()), canvas, registry, scope)
        assertNotNull(runtime)
        try {
            assertNotSame(PluginKindCatalog.Empty, canvas.kinds.target)
            assertTrue(runtime!!.health().isEmpty())
            assertTrue(registry.removeSource(PluginActionTools.SOURCE_ID), "the plugin tool source is registered")
        } finally {
            runtime?.close()
        }
    }

    @Test
    fun flagsDefaultOnUnderTheHomeLettaDir() {
        val flags = PluginHostFlags()
        assertFalse(flags.off)
        assertTrue(PluginHostFlags("OFF").off)
        assertEquals(Path.of("/home/u", ".baken", "plugins"), flags.root("/home/u"))
        assertEquals(Path.of("/x/p"), PluginHostFlags(dir = "/x/p").root("/home/u"))
    }
}
