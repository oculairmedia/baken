package ca.oculair.baken.data.voice.audio.desktop

import ca.oculair.baken.data.voice.local.FakeLocalRecognizer
import ca.oculair.baken.data.voice.session.listening.ServerFirstRecognizer
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

class DesktopRecognitionTest {
    private val native = FakeLocalRecognizer()

    @Test
    fun windowsOptsIn() {
        assertIs<ServerFirstRecognizer>(desktopRecognition("Windows 11", native))
    }

    @Test
    fun linuxKeepsDefault() {
        assertSame(native, desktopRecognition("Linux", native))
    }

    @Test
    fun macKeepsDefault() {
        assertSame(native, desktopRecognition("Mac OS X", native))
    }
}
