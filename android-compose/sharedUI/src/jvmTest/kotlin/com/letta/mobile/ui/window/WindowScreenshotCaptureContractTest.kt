package com.letta.mobile.ui.window

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class WindowScreenshotCaptureContractTest {
    @Test
    fun matchesTheExactTitleAndProcessAndReturnsPngPixels() = runTest {
        val title = "Letta phone preview"
        val capture: WindowScreenshotCapture = NucleusWindowScreenshotCapture(
            pid = { 10L },
            supported = { true },
            windows = {
                listOf(window(1L, title, pid = 11L), window(2L, "$title - edited"), window(3L, title))
            },
            capture = { id ->
                assertEquals(3L, id)
                val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
                image.setRGB(0, 0, 0xff13579b.toInt())
                ByteArrayOutputStream().use { out ->
                    check(ImageIO.write(image, "png", out))
                    out.toByteArray()
                }
            },
            io = StandardTestDispatcher(testScheduler),
        )

        val bytes = assertNotNull(capture.capturePng(title))
        val image = assertNotNull(ImageIO.read(bytes.inputStream()))
        assertEquals(2, image.width)
        assertEquals(1, image.height)
        assertEquals(0xff13579b.toInt(), image.getRGB(0, 0))
    }

    @Test
    fun unsupportedCaptureSkipsEnumeration() = runTest {
        val capture: WindowScreenshotCapture = NucleusWindowScreenshotCapture(
            pid = { error("Capture is unsupported") },
            supported = { false },
            windows = { error("Capture is unsupported") },
            capture = { error("Capture is unsupported") },
            io = StandardTestDispatcher(testScheduler),
        )

        assertNull(capture.capturePng("Letta phone"))
    }

    @Test
    fun refusesMissingForeignOrAmbiguousWindows() = runTest {
        val title = "Letta phone"
        val capture: WindowScreenshotCapture = NucleusWindowScreenshotCapture(
            pid = { 10L },
            supported = { true },
            windows = {
                listOf(window(1L, title), window(2L, title), window(3L, "Foreign", pid = 11L))
            },
            capture = { error("There is no unique matching window owned by this process") },
            io = StandardTestDispatcher(testScheduler),
        )

        assertNull(capture.capturePng(title))
        assertNull(capture.capturePng("Foreign"))
        assertNull(capture.capturePng("Missing"))
    }

    @Test
    fun unavailableNativeBindingReturnsNoCapture() = runTest {
        val capture: WindowScreenshotCapture = NucleusWindowScreenshotCapture(
            supported = { throw UnsatisfiedLinkError("Missing native bridge") },
            io = StandardTestDispatcher(testScheduler),
        )

        assertNull(capture.capturePng("Letta phone"))
    }

    private fun window(id: Long, title: String, pid: Long = 10L): NucleusWindowScreenshotCapture.Window =
        NucleusWindowScreenshotCapture.Window(id, title, pid)
}
