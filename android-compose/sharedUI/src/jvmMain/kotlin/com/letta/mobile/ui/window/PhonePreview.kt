package com.letta.mobile.ui.window

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import dev.nucleusframework.window.tao.TaoMonitors
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.floor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Captures one application window as PNG, or returns null if it cannot be captured. */
fun interface WindowScreenshotCapture {
    /** Captures the app's visible window matching [windowTitle]. */
    suspend fun capturePng(windowTitle: String): ByteArray?
}

/** Scales the framed phone preview down to fit the primary monitor's usable area. */
fun phonePreviewZoomFor(deviceHeightDp: Int, frameDp: Int): Float =
    phonePreviewZoomFor(deviceHeightDp, frameDp, TaoPhoneMonitorWorkArea())

internal fun phonePreviewZoomFor(deviceHeightDp: Int, frameDp: Int, monitors: PhoneMonitorWorkArea): Float {
    val workArea = monitors.primaryWorkArea() ?: return 1f
    val width = (workArea.right - workArea.left).value
    val height = (workArea.bottom - workArea.top).value
    val available = minOf(width, height) - WINDOW_CHROME_DP
    val needed = deviceHeightDp + 2 * frameDp
    if (available >= needed) return 1f
    return (floor(available / needed / ZOOM_STEP) * ZOOM_STEP).toFloat().coerceAtLeast(MIN_ZOOM)
}

/** Fits a desktop preview within the primary monitor's logical work area. */
fun fitPhonePreviewWindow(size: DpSize): DpSize = fitPhonePreviewWindow(size, TaoPhoneMonitorWorkArea())

internal fun fitPhonePreviewWindow(size: DpSize, monitors: PhoneMonitorWorkArea): DpSize {
    val area = monitors.primaryWorkArea() ?: return size
    return DpSize(minOf(size.width, area.right - area.left), minOf(size.height, area.bottom - area.top))
}

internal fun interface PhoneMonitorWorkArea {
    fun primaryWorkArea(): DpRect?
}

internal class TaoPhoneMonitorWorkArea(
    private val monitors: () -> List<Monitor> = { TaoMonitors.all().map { Monitor(it.workAreaDp(), it.isPrimary) } },
) : PhoneMonitorWorkArea {
    internal data class Monitor(val logicalWorkArea: DpRect, val isPrimary: Boolean)

    override fun primaryWorkArea(): DpRect? = try {
        val displays = monitors()
        val primary = displays.firstOrNull { it.isPrimary } ?: displays.firstOrNull()
        primary?.logicalWorkArea
    } catch (failure: LinkageError) {
        System.err.println("PHONE: native monitor geometry unavailable: " + failure.message)
        null
    }
}

/** Saves the capture under [directory] with the phone preview's timestamped filename. */
suspend fun WindowScreenshotCapture.savePhonePreview(
    windowTitle: String,
    prefix: String,
    directory: File,
): File? {
    val png = capturePng(windowTitle) ?: return null
    return withContext(Dispatchers.IO) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val slug = prefix.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        directory.mkdirs()
        directory.resolve("$slug-$timestamp.png").apply { writeBytes(png) }
    }
}

private const val WINDOW_CHROME_DP = 48
private const val ZOOM_STEP = 0.05
private const val MIN_ZOOM = 0.4f
