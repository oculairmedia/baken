package com.letta.mobile.ui.window

import dev.nucleusframework.screencapture.ScreenCapture
import dev.nucleusframework.screencapture.ScreenCaptureException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Binds the phone preview's capture port to the native desktop capture API. */
fun nativeWindowScreenshotCapture(): WindowScreenshotCapture = NucleusWindowScreenshotCapture()

/** Native Nucleus binding for the phone preview capture port. */
internal class NucleusWindowScreenshotCapture(
    private val pid: () -> Long = { ProcessHandle.current().pid() },
    private val supported: () -> Boolean = { ScreenCapture.isWindowCaptureSupported },
    private val windows: () -> List<Window> = { ScreenCapture.windows().map { Window(it.id, it.title, it.pid) } },
    private val capture: (Long) -> ByteArray = { id -> ScreenCapture.captureWindow(id).toPng() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : WindowScreenshotCapture {
    internal data class Window(val id: Long, val title: String, val pid: Long)

    override suspend fun capturePng(windowTitle: String): ByteArray? = withContext(io) {
        try {
            if (!supported() || windowTitle.isBlank()) return@withContext null
            val owner = pid()
            val target = windows().singleOrNull { it.pid == owner && it.title == windowTitle }
                ?: return@withContext null
            capture(target.id)
        } catch (failure: LinkageError) {
            System.err.println("PHONE: native window capture unavailable: " + failure.message)
            null
        } catch (failure: ScreenCaptureException) {
            println("PHONE: screenshot failed: ${failure.message}")
            null
        }
    }
}
