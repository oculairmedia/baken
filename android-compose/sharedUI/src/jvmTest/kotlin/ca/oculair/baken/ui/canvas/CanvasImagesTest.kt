package ca.oculair.baken.ui.canvas

import androidx.compose.ui.geometry.Offset
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.bounds
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Images are made small enough to live in the drawing before they are placed on the board. */
class CanvasImagesTest {

    @Test
    fun exifOrientationPreservesAllFourCornersAtFullAndReducedSize() {
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        val source = BufferedImage(96, 64, BufferedImage.TYPE_INT_RGB)
        val pen = source.createGraphics()
        colors.forEachIndexed { i, color ->
            pen.color = color
            pen.fillRect(i % 2 * 48, i / 2 * 32, 48, 32)
        }
        pen.dispose()
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(source, "jpg", it) }.toByteArray()
        // Expected source quadrant at each output corner, in reading order.
        val orders = listOf("0123", "1032", "3210", "2301", "0213", "2031", "3120", "1302")
        orders.forEachIndexed { index, order ->
            val tagged = withOrientation(jpeg, index + 1)
            for (edge in listOf(96, 48)) {
                val ready = assertNotNull(prepareCanvasImage(tagged, edge))
                val image = ImageIO.read(ByteArrayInputStream(ready.bytes))
                val w = if (index < 4) edge else edge * 2 / 3
                val h = if (index < 4) edge * 2 / 3 else edge
                assertEquals(w to h, ready.width to ready.height)
                assertEquals(w to h, image.width to image.height)
                order.forEachIndexed { i, quadrant ->
                    val pixel = image.getRGB(if (i % 2 == 0) 4 else w - 5, if (i < 2) 4 else h - 5)
                    // Compare the high bit of each channel to tolerate JPEG rounding.
                    assertEquals(colors[quadrant.digitToInt()].rgb and 0x808080, pixel and 0x808080, "EXIF ${index + 1}, corner $i")
                }
            }
        }
    }

    private fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        // APP1 with one little-endian TIFF SHORT tag (0x0112).
        val exif = byteArrayOf(
            -1, -31, 0, 34, 69, 120, 105, 102, 0, 0, 73, 73, 42, 0, 8, 0, 0, 0,
            1, 0, 18, 1, 3, 0, 1, 0, 0, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0, 0,
        )
        return jpeg.copyOf(2) + exif + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun encoded(width: Int, height: Int, alpha: Boolean, format: String): ByteArray {
        val image = BufferedImage(width, height, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
        // Noise, as a photo is: flat colour would compress to nothing and prove nothing.
        val random = java.util.Random(7)
        for (y in 0 until height) for (x in 0 until width) {
            val a = if (alpha) 128 else 255
            image.setRGB(x, y, (a shl 24) or (random.nextInt(0xFFFFFF)))
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    @Test
    fun aLargePhotoIsScaledToTheCapAndKeepsItsShape() {
        val photo = encoded(4000, 3000, alpha = false, format = "png")
        val ready = assertNotNull(prepareCanvasImage(photo))
        assertEquals(2048, ready.width)
        assertEquals(1536, ready.height)
        val back = ImageIO.read(ByteArrayInputStream(ready.bytes))
        assertEquals(2048, back.width, "the bytes are the scaled image")
        assertTrue(ready.bytes.size < photo.size, "and smaller than what came in")
        // No transparency: stored as JPEG.
        assertEquals(0xFF.toByte(), ready.bytes[0])
        assertEquals(0xD8.toByte(), ready.bytes[1])
    }

    @Test
    fun transparencySurvives() {
        val ready = assertNotNull(prepareCanvasImage(encoded(300, 200, alpha = true, format = "png")))
        assertEquals(300, ready.width, "a small image is not enlarged")
        assertEquals(0x89.toByte(), ready.bytes[0], "kept as PNG")
        assertTrue(ImageIO.read(ByteArrayInputStream(ready.bytes)).colorModel.hasAlpha())
    }

    @Test
    fun incompletePixelDataCannotBecomeAnAttachment() {
        for (format in listOf("png", "jpg")) {
            val bytes = encoded(400, 300, false, format)
            assertNull(prepareCanvasImage(bytes.copyOf(bytes.size / 2)), format)
            assertNull(prepareCanvasImage(bytes.copyOf(32)), "$format header only")
        }
    }

    @Test
    fun fineLinesAreFilteredWithoutLosingSmallText() {
        val source = BufferedImage(4000, 200, BufferedImage.TYPE_INT_RGB)
        val pen = source.createGraphics()
        pen.color = Color.WHITE
        pen.fillRect(0, 0, 4000, 200)
        pen.color = Color.BLACK
        for (x in 0 until 4000 step 2) pen.drawLine(x, 0, x, 80)
        pen.font = Font(Font.SANS_SERIF, Font.PLAIN, 22)
        pen.drawString("The quick brown fox 123456789", 5, 130)
        pen.dispose()
        val bytes = ByteArrayOutputStream().also { ImageIO.write(source, "png", it) }.toByteArray()
        val ready = assertNotNull(prepareCanvasImage(bytes))
        val actual = ImageIO.read(ByteArrayInputStream(ready.bytes))
        val reference = BufferedImage(2048, 102, BufferedImage.TYPE_INT_RGB)
        val graphics = reference.createGraphics()
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        graphics.drawImage(source, 0, 0, 2048, 102, null)
        graphics.dispose()
        assertTrue(contrast(actual, 20..20) < contrast(reference, 20..20), "less aliasing than bilinear")
        assertTrue(contrast(actual, 52..70) > contrast(reference, 52..70) * 0.6, "text remains legible")
    }

    private fun contrast(image: BufferedImage, rows: IntRange): Double {
        val values = rows.flatMap { y -> (0 until 180).map { x -> image.getRGB(x, y) and 255 } }
        val mean = values.average()
        return kotlin.math.sqrt(values.map { (it - mean) * (it - mean) }.average())
    }

    @Test
    fun notAnImageIsNothing() {
        assertNull(prepareCanvasImage("not an image".encodeToByteArray()))
    }

    @Test
    fun severalImagesAreFannedOutFromThePoint() {
        val controller = DrawBoxController(Reducer(UseCase()))
        val one = assertNotNull(prepareCanvasImage(encoded(200, 100, alpha = false, format = "png")))
        CanvasImages.insert(controller, listOf(one, one, one), Offset(500f, 400f))
        val images = controller.state.value.elements.filterIsInstance<Element.Image>()
        assertEquals(3, images.size)
        assertEquals(Offset(500f, 400f), images[0].bounds().center)
        assertEquals(Offset(500f + CanvasImages.STAGGER * 2, 400f + CanvasImages.STAGGER * 2), images[2].bounds().center)
    }
}
