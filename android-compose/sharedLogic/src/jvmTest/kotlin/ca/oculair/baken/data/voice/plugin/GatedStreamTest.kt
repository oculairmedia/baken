package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.DownloadRange
import ca.oculair.baken.data.voice.plugin.runtime.gatedStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GatedStreamTest {
    private val origin = URL("https://huggingface.co/model")
    private val storage = URL("https://example.org/signed")

    private class Response(url: URL, val status: Int) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String) = if (name == "Content-Range") "bytes 3-9/10" else "https://example.org/signed"
        override fun getInputStream() = "content".byteInputStream()
    }

    @Test fun resumedRedirect() {
        val initial = Response(origin, 302)
        val final = Response(storage, 206)
        gatedStream(origin, "fake", DownloadRange(10, 3)) { if (it.host == origin.host) initial else final }.close()
        assertEquals("bytes=3-", final.getRequestProperty("Range"))
        assertNull(final.getRequestProperty("Authorization"))
        assertFailsWith<IllegalStateException> { gatedStream(origin, "fake", DownloadRange(10, 3)) { Response(it, 200) } }
    }

    @Test fun noToken() {
        assertFailsWith<IllegalArgumentException> { gatedStream(origin, null) { error("network") } }
    }

    @Test fun refusedTerms() {
        assertFailsWith<IllegalStateException> { gatedStream(origin, "fake") { Response(it, 403) } }
    }

    @Test fun redirectDropsCredentials() {
        val initial = Response(origin, 302)
        val final = Response(storage, 200)
        val bytes = gatedStream(origin, "fake") { if (it.host == origin.host) initial else final }
        assertEquals("content", bytes.use { it.readBytes().decodeToString() })
        assertEquals("Bearer fake", initial.getRequestProperty("Authorization"))
        assertNull(final.getRequestProperty("Authorization"))
    }
}
