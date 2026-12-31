package ca.oculair.baken.data.controller.node.iroh.preview

import ca.oculair.baken.data.controller.node.iroh.restoreHistoryImages
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class ImagePreviewsTest {
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun fallbackSkipsOversizedRowsAndSharesOneDeadline() = runTest {
        val rows = JsonArray(listOf(4_000_000, 200_000, 200_000).mapIndexed { id, bytes ->
            Json.parseToJsonElement(
                """{"id":"$id","content":[{"lcp_image":{"message_id":"$id","part_index":0,"bytes":$bytes}},"keep"]}""",
            )
        })
        val calls = mutableListOf<Int>()
        val result = restoreHistoryImages(rows, rows, { emptyMap() }) {
            calls += it
            delay(5.seconds)
            null
        } as JsonArray
        assertEquals(listOf(1), calls)
        assertEquals(2000L, testScheduler.currentTime)
        assertEquals(listOf("0", "1", "2"), result.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        assertTrue(result.all { "too_large" in it.toString() && "keep" in it.toString() })
    }

    private fun png(seed: Int): ByteArray {
        val image = BufferedImage(1800, 650, BufferedImage.TYPE_INT_ARGB)
        val random = java.util.Random(seed.toLong())
        for (y in 100 until 650) {
            for (x in 0 until 1800) image.setRGB(x, y, random.nextInt() or -16777216)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun previewScalesFirstFrameFlattensAlphaAndReusesCache() {
        val directory = Files.createTempDirectory("history-pictures").toFile()
        try {
            val bytes = png(1)
            val cache = PreviewCache(directory)
            val first = checkNotNull(cache.get(bytes, 1600))
            val file = directory.listFiles()!!.single()
            file.setLastModified(1000)
            val hit = checkNotNull(cache.get(bytes, 1600))
            assertTrue(file.lastModified() > 1000 && hit.jpeg.contentEquals(first.jpeg))
            val decoded = ImageIO.read(hit.jpeg.inputStream())
            assertEquals(1600, decoded.width)
            assertEquals(-1, decoded.getRGB(10, 10))
            PreviewCache(directory, 1).get(bytes, 800)
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun previewNeverChangesOriginal() {
        val data = Base64.getEncoder().encodeToString(png(2))
        val part = buildJsonObject {
            put("type", "image")
            put("source", buildJsonObject { put("type", "base64"); put("media_type", "image/png"); put("data", data) })
        }
        val row = buildJsonObject { put("id", "test"); put("content", JsonArray(listOf(part))) }
        val preview = ImagePreviews.original(ImagePreviews.row(row), 0)
        assertEquals("image/jpeg", preview.getValue("source").jsonObject.getValue("media_type").jsonPrimitive.content)
        assertEquals(part, ImagePreviews.original(row, 0))
        assertTrue(preview.containsKey("original_image"))
    }
}
