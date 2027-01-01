package ca.oculair.baken.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Shared source and loader contract for Android, desktop and web. */
class ReplyImageTest {
    private val lan = "http://192.168.50.90:8378/neutral.png"
    private val picture = ReplyPart.Picture("neutral", lan)

    @Test
    fun lanAndHttpsLoadOnce() = runTest {
        val requests = mutableListOf<String>()
        val loader = ReplyImageLoader { requests.add(it); ColorPainter(Color.Red) }
        val secure = picture.copy(address = "https://example.org/image")
        assertIs<Preview.Shown>(picture.preview(loader))
        assertIs<Preview.Shown>(secure.preview(loader))
        assertEquals(listOf(lan, secure.address), requests)
        assertEquals(Preview.Unavailable, picture.preview(null))
    }

    @Test
    fun notFoundTimeoutAndRetry() = runTest {
        // Coil maps both 404 and timeout ErrorResults to a missing painter.
        var attempts = 0
        val loader = ReplyImageLoader { if (++attempts <= 2) null else ColorPainter(Color.Blue) }
        assertEquals(Preview.Failed, picture.preview(loader))
        assertEquals(Preview.Failed, picture.preview(loader))
        assertIs<Preview.Shown>(picture.preview(loader))
        assertEquals(3, attempts)
    }

    @Test
    fun dataIsBounded() {
        val prefix = "data:image/png;base64,"
        assertEquals(ReplyAddress.Embedded, replyAddress(prefix + "iVBORw0KGgo="))
        assertEquals(ReplyAddress.Unavailable, replyAddress(prefix + "A".repeat(1_400_000)))
        assertEquals(ReplyAddress.Unavailable, replyAddress("data:text/html;base64,YQ=="))
    }

    @Test
    fun unsupportedNeverLoadsOrLinks() = runTest {
        for (address in listOf("sandbox:/mnt/data/test.png", "file:///test", "test.png", "unknown:test")) {
            val local = picture.copy(address = address)
            assertEquals(null, local.link)
            assertEquals(Preview.Unavailable, local.preview(ReplyImageLoader { error("unexpected request") }))
        }
    }

    @Test
    fun halfTagIsHeldUntilComplete() {
        val tag = "![neutral]($lan)"
        assertEquals(emptyList(), replyParts(tag.dropLast(1), streaming = true))
        assertEquals(listOf<ReplyPart>(picture), replyParts(tag, streaming = true))
    }

    @Test
    fun sentenceKeepsAltLinkAndCodeStaysLiteral() {
        val tag = "![neutral]($lan)"
        val expected = listOf(ReplyPart.Body("See [neutral]($lan) here."), picture)
        assertEquals(expected, replyParts("See $tag here.", streaming = false))
        assertEquals(listOf<ReplyPart>(ReplyPart.Body("`$tag`")), replyParts("`$tag`", streaming = false))
    }

    @Test
    fun bracketsWithoutAnAddressStayText() {
        for (literal in listOf("![x]", "See ![x] here.", "![x](unfinished\nmore")) {
            assertEquals(listOf<ReplyPart>(ReplyPart.Body(literal)), replyParts(literal, streaming = false))
        }
        val mixed = replyParts("![x] and ![neutral]($lan)", streaming = false)
        assertEquals(listOf(ReplyPart.Body("![x] and [neutral]($lan)"), picture), mixed)
    }

    @Test
    fun streamingPreservesCodeProseAndLongLines() {
        for (literal in listOf(
            "```rust\nvec![\nmore", "```rust\n![alt](abc", "`![alt](abc` after", "![ in prose after",
            "![x](unfinished\nmore", "![x](unfinished more", "![x](" + "a".repeat(2049), "![" + "a".repeat(257) + "](abc",
        )) {
            assertEquals(listOf<ReplyPart>(ReplyPart.Body(literal)), replyParts(literal, streaming = true))
        }
        val data = "![x](data:image/png;base64," + "A".repeat(8192)
        assertEquals(emptyList(), replyParts(data, streaming = true))
    }
}
