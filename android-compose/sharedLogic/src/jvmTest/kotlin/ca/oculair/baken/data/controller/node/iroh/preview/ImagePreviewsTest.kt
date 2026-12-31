package ca.oculair.baken.data.controller.node.iroh.preview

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
