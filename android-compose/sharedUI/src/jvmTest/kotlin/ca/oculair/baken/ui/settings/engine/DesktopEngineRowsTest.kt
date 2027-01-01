package ca.oculair.baken.ui.settings.engine

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.plugin.desktopPlugins
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.audio.desktop.DesktopVoiceAudio
import ca.oculair.baken.ui.chat.voice.DeferredSpeechAudio
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Desktop uses the same opt-in rows and readable names as the phone. */
class DesktopEngineRowsTest {
    @Test fun linuxAvailabilityFollowsChoice() {
        if (System.getProperty("os.name") != "Linux" || System.getProperty("os.arch") !in setOf("amd64", "x86_64")) return
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        val audio = DeferredSpeechAudio(DesktopVoiceAudio, store) { desktopPlugins(store) }
        val selection = store.listeningSelection
        fun available() = audio.localRecognizer()?.availability(null)?.available == true
        assertEquals(false, available())
        store.listeningEngineId = "miskal-en"
        assertEquals("miskal-en", selection.value)
        assertEquals(true, available())
        store.listeningEngineId = null
        assertEquals(null, selection.value)
        assertEquals(false, available())
    }

    @Test fun defaultChatAndVoiceSkipCatalog() = runBlocking {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        var creations = 0
        val audio = DeferredSpeechAudio(DesktopVoiceAudio, store) { creations++; desktopPlugins(store) }
        assertEquals(0, creations)
        assertEquals(DesktopVoiceAudio.deviceSpeech, audio.deviceSpeech)
        assertEquals(DesktopVoiceAudio.localRecognizer(), audio.localRecognizer())
        audio.openSpeech(this)?.close()
        assertEquals(0, creations)
    }

    @Test fun settingsRows() {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        val rows = desktopPlugins(store).asEngineCatalog().entries()
        val os = System.getProperty("os.name")
        val x64 = System.getProperty("os.arch") in setOf("amd64", "x86_64")
        val supported = x64 && (os.startsWith("Windows") || os == "Linux")
        val names = if (supported) listOf("Miskal English") else emptyList()
        assertEquals(names, rows.take(1).map { it.name })
    }
}
