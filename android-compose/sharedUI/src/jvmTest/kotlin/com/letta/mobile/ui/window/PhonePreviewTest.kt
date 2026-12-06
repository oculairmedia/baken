package com.letta.mobile.ui.window

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class PhonePreviewTest {
    @Test
    fun usesThePrimaryMonitorsLogicalWorkAreaAtANonzeroOrigin() {
        val secondary = monitor(DpRect(0.dp, 0.dp, 1920.dp, 1080.dp), primary = false)
        val primary = monitor(DpRect((-800).dp, 100.dp, 0.dp, 800.dp), primary = true)
        val monitors = TaoPhoneMonitorWorkArea { listOf(secondary, primary) }

        val zoom = phonePreviewZoomFor(deviceHeightDp = 915, frameDp = 10, monitors = monitors)

        assertEquals(0.65f, zoom, absoluteTolerance = 0.0001f)
    }

    @Test
    fun usesTheFirstMonitorWhenNoPrimaryIsMarked() {
        val first = monitor(DpRect(500.dp, (-700).dp, 900.dp, 700.dp), primary = false)
        val monitors = TaoPhoneMonitorWorkArea { listOf(first) }

        assertEquals(0.4f, phonePreviewZoomFor(deviceHeightDp = 915, frameDp = 10, monitors = monitors))
    }

    @Test
    fun defaultsToFullZoomWithoutAReportedMonitor() {
        val monitors = TaoPhoneMonitorWorkArea { emptyList() }

        assertEquals(1f, phonePreviewZoomFor(deviceHeightDp = 915, frameDp = 10, monitors = monitors))
    }

    @Test
    fun playgroundClampsToLogicalDimensionsAndKeepsItsSizeWithoutAMonitor() {
        val requested = DpSize(1200.dp, 800.dp)
        val area = DpRect((-800).dp, 100.dp, 0.dp, 1000.dp)
        assertEquals(DpSize(800.dp, 800.dp), fitPhonePreviewWindow(requested) { area })
        assertEquals(requested, fitPhonePreviewWindow(requested) { null })
    }

    private fun monitor(area: DpRect, primary: Boolean): TaoPhoneMonitorWorkArea.Monitor =
        TaoPhoneMonitorWorkArea.Monitor(area, primary)
}
