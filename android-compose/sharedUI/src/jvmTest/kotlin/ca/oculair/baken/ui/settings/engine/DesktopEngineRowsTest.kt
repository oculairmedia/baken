package ca.oculair.baken.ui.settings.engine

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.plugin.desktopPlugins
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import kotlin.test.Test
import kotlin.test.assertEquals

/** Desktop uses the same opt-in rows and readable names as the phone. */
class DesktopEngineRowsTest {
    @Test fun settingsRows() {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        val rows = desktopPlugins(store).rows().entries()
        val os = System.getProperty("os.name")
        val x64 = System.getProperty("os.arch") in setOf("amd64", "x86_64")
        val supported = x64 && (os.startsWith("Windows") || os == "Linux")
        val names = if (supported) listOf("Miskal English") else emptyList()
        assertEquals(names, rows.take(1).map { it.name })
    }
}
