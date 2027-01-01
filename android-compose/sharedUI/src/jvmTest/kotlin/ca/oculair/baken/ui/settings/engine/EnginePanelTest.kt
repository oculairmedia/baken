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

    private class Ear(override val installed: Boolean) : SpeechEngineRow {
        override val id = "ear"
        override val name = id
        override val languages = listOf("en")
        override val license = "Apache"
        override val bytes = 10L
        override val speaking = false
        override val hint = ""
        override val credits = ""
        override val links = emptyMap<String, String>()
        override val presets = emptyList<String>()
        override val adjustableSpeed = false
    }

    private class Catalog : EngineCatalog {
        var available = false
        var installed = false
        var chosen: String? = null
        val download = CompletableDeferred<Unit>()
        override fun entries() = if (available) listOf(Ear(installed)) else emptyList()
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
