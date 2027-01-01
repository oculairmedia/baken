package ca.oculair.baken.ui.settings.engine

import ca.oculair.baken.data.voice.plugin.SpeechEngineRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class EnginePanelTest {
    @Test
    fun catalogStates() = runTest {
        val catalog = Catalog()
        val panel = EnginePanel(catalog, this)
        assertTrue(panel.entries.isEmpty())
        catalog.available = true
        panel.restore()
        yield()
        assertTrue(!panel.entries.single().installed)
        panel.install("ear")
        yield()
        assertEquals(5L, panel.progress)
        panel.cancel()
        yield()
        assertTrue(!panel.failed)
        catalog.download.complete(Unit)
        panel.install("ear")
        yield()
        assertTrue(panel.entries.single().installed)
        panel.choose("ear")
        assertEquals("ear", catalog.chosen)
        panel.remove("ear")
        yield()
        assertTrue(panel.missing(catalog.chosen))
        catalog.available = false
        panel.install("ear")
        yield()
        assertTrue(panel.failed)
    }

    private class Catalog : EngineCatalog {
        var available = false
        var installed = false
        var chosen: String? = null
        val download = CompletableDeferred<Unit>()
        override fun entries() = if (available) listOf(
            SpeechEngineRow("ear", "ear", false, listOf("en"), "Apache", 10, installed, "", "", emptyMap(), emptyList(), false),
        ) else emptyList()
        override fun choose(id: String?) { chosen = id }
        override suspend fun restore() = Unit
        override suspend fun install(id: String, progress: (Long) -> Unit) {
            check(available)
            progress(5)
            download.await()
            installed = true
        }
        override suspend fun remove(id: String) { installed = false }
    }
}
